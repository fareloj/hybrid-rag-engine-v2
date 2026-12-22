package com.ragv2.gateway;

import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.yaml.snakeyaml.Yaml;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:v1_openapi_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local",
        "rag.limits.rate-limit-query-per-minute=10000",
        "rag.limits.rate-limit-ingest-per-minute=10000",
        "rag.limits.rate-limit-auth-failures-per-minute=10000"
})
class V1OpenApiTest {
    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AiPythonClient aiPythonClient;

    @MockitoBean
    private EngineRustClient engineRustClient;

    private String fetchSpec() throws Exception {
        MvcResult result = mockMvc.perform(get("/v1/openapi.yaml").header("X-Request-Id", "req-openapi"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", "req-openapi"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"))
                .andReturn();
        MockHttpServletResponse response = result.getResponse();
        assertThat(response.getContentType()).startsWith("application/yaml");
        assertThat(response.getContentType()).doesNotContain("octet-stream");
        return response.getContentAsString();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        assertThat(value).isInstanceOf(Map.class);
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object value) {
        assertThat(value).isInstanceOf(List.class);
        return (List<Object>) value;
    }

    private static Map<String, Object> mapAt(Map<String, Object> root, String... path) {
        Object current = root;
        for (String key : path) {
            current = asMap(current).get(key);
            assertThat(current).as("path %s", String.join(".", path)).isNotNull();
        }
        return asMap(current);
    }

    @Test
    void servesStaticOpenApiYamlPubliclyAndParsesAsValidYaml() throws Exception {
        String body = fetchSpec();
        assertThat(body).contains("openapi: 3.1.1");
        String resourceBody = new ClassPathResource("static/v1/openapi.yaml")
                .getContentAsString(StandardCharsets.UTF_8);
        assertThat(body.trim()).isEqualTo(resourceBody.trim());

        Object loaded = new Yaml().load(body);
        Map<String, Object> root = asMap(loaded);
        assertThat(root.get("openapi")).isEqualTo("3.1.1");
        Map<String, Object> info = asMap(root.get("info"));
        assertThat(info.get("title")).isEqualTo("Hybrid RAG Engine v2 API");
        assertThat(info.get("version")).isEqualTo("0.3.1");
        assertThat(asMap(root.get("paths"))).isNotEmpty();
        assertThat(asMap(root.get("components"))).containsKeys("schemas", "responses", "securitySchemes");
    }

    @Test
    void specCoversAllEndpointsSchemasSecurityErrorsAndLimits() throws Exception {
        String raw = fetchSpec();
        Map<String, Object> root = asMap(new Yaml().load(raw));
        assertRefsResolve(root, root);

        Map<String, Object> paths = asMap(root.get("paths"));
        assertThat(paths).containsKeys(
                "/v1/health",
                "/v1/ingest",
                "/v1/query",
                "/v1/documents",
                "/v1/documents/{doc_id}",
                "/v1/openapi.yaml",
                "/v1/embeddings",
                "/v1/chat/completions",
                "/v1/models"
        );

        // --- public health ---
        Map<String, Object> healthOp = asMap(mapAt(root, "paths", "/v1/health").get("get"));
        assertThat(healthOp).isNotNull();
        assertThat(asList(healthOp.get("security"))).isEmpty();
        Map<String, Object> healthResponses = asMap(healthOp.get("responses"));
        assertThat(healthResponses).containsKeys("200", "503");
        assertJsonRefSchema(mapAt(root, "paths", "/v1/health"), "get", "200", "HealthResponse");
        assertJsonRefSchema(mapAt(root, "paths", "/v1/health"), "get", "503", "HealthResponse");

        // --- public openapi endpoint ---
        Map<String, Object> openapiOp = asMap(mapAt(root, "paths", "/v1/openapi.yaml").get("get"));
        assertThat(asList(openapiOp.get("security"))).isEmpty();
        assertThat(asMap(openapiOp.get("responses"))).containsKey("200");
        Map<String, Object> openapiContent = asMap(asMap(asMap(openapiOp.get("responses")).get("200")).get("content"));
        assertThat(openapiContent).containsKey("application/yaml");

        // --- ingest ---
        Map<String, Object> ingestOp = asMap(mapAt(root, "paths", "/v1/ingest").get("post"));
        assertProtectedOptionalAuth(ingestOp);
        Map<String, Object> ingestContent = asMap(asMap(ingestOp.get("requestBody")).get("content"));
        assertThat(ingestContent).containsKeys("application/json", "multipart/form-data");
        assertRefSchema(asMap(asMap(ingestContent.get("application/json")).get("schema")), "IngestJsonRequest");
        assertRefSchema(asMap(asMap(ingestContent.get("multipart/form-data")).get("schema")), "IngestMultipartRequest");
        assertThat(asMap(ingestOp.get("responses"))).containsKeys(
                "200", "201", "400", "401", "403", "409", "413", "415", "422", "429", "502", "503"
        );
        assertJsonRefSchema(mapAt(root, "paths", "/v1/ingest"), "post", "201", "IngestResponse");
        assertJsonRefSchema(mapAt(root, "paths", "/v1/ingest"), "post", "200", "IngestResponse");

        // --- query ---
        Map<String, Object> queryOp = asMap(mapAt(root, "paths", "/v1/query").get("post"));
        assertProtectedOptionalAuth(queryOp);
        Map<String, Object> queryContent = asMap(asMap(queryOp.get("requestBody")).get("content"));
        assertThat(queryContent).containsKey("application/json");
        assertRefSchema(asMap(asMap(queryContent.get("application/json")).get("schema")), "QueryRequest");
        assertThat(asMap(queryOp.get("responses"))).containsKeys(
                "200", "400", "401", "403", "413", "415", "429", "502", "503"
        );
        assertJsonRefSchema(mapAt(root, "paths", "/v1/query"), "post", "200", "QueryResponse");

        // --- documents list ---
        Map<String, Object> listOp = asMap(mapAt(root, "paths", "/v1/documents").get("get"));
        assertProtectedOptionalAuth(listOp);
        assertThat(asMap(listOp.get("responses"))).containsKeys("200", "400", "401", "403", "500");
        Map<String, Object> listResponse = asMap(asMap(listOp.get("responses")).get("200"));
        Map<String, Object> listSchema = asMap(asMap(listResponse.get("content")).get("application/json"));
        assertThat(asMap(listSchema.get("schema")).get("type")).isEqualTo("array");
        assertRefSchema(asMap(asMap(listSchema.get("schema")).get("items")), "Document");
        Map<String, Object> listHeaders = asMap(listResponse.get("headers"));
        assertThat(listHeaders).containsKeys("X-Total-Count", "Link");
        assertThat(asMap(asMap(listHeaders.get("X-Total-Count")).get("schema")).get("type"))
                .isEqualTo("integer");
        assertThat(asMap(asMap(listHeaders.get("Link")).get("schema")).get("type"))
                .isEqualTo("string");
        List<Object> listParams = asList(listOp.get("parameters"));
        assertThat(listParams).hasSize(2);
        Map<String, Object> limitParam = listParams.stream()
                .map(V1OpenApiTest::asMap)
                .filter(param -> "limit".equals(param.get("name")))
                .findFirst()
                .orElseThrow();
        assertThat(limitParam.get("in")).isEqualTo("query");
        assertThat(limitParam.get("required")).isEqualTo(false);
        assertThat(asMap(limitParam.get("schema")).get("type")).isEqualTo("integer");
        assertThat(asMap(limitParam.get("schema")).get("minimum")).isEqualTo(1);
        assertThat(asMap(limitParam.get("schema")).get("maximum")).isEqualTo(200);
        Map<String, Object> cursorParam = listParams.stream()
                .map(V1OpenApiTest::asMap)
                .filter(param -> "cursor".equals(param.get("name")))
                .findFirst()
                .orElseThrow();
        assertThat(cursorParam.get("in")).isEqualTo("query");
        assertThat(cursorParam.get("required")).isEqualTo(false);
        assertThat(asMap(cursorParam.get("schema")).get("type")).isEqualTo("string");
        assertThat(asMap(cursorParam.get("schema")).get("maxLength")).isEqualTo(512);

        // --- document detail/delete ---
        Map<String, Object> documentPath = mapAt(root, "paths", "/v1/documents/{doc_id}");
        List<Object> parameters = asList(documentPath.get("parameters"));
        assertThat(parameters).hasSize(1);
        Map<String, Object> docIdParam = asMap(parameters.get(0));
        assertThat(docIdParam.get("name")).isEqualTo("doc_id");
        assertThat(docIdParam.get("in")).isEqualTo("path");
        assertThat(docIdParam.get("required")).isEqualTo(true);
        assertThat(asMap(docIdParam.get("schema")).get("pattern")).isEqualTo("^[A-Za-z0-9._-]{1,64}$");

        Map<String, Object> getDocOp = asMap(documentPath.get("get"));
        assertProtectedOptionalAuth(getDocOp);
        assertThat(asMap(getDocOp.get("responses"))).containsKeys("200", "400", "401", "403", "404");
        assertJsonRefSchema(documentPath, "get", "200", "Document");
        Map<String, Object> deleteDocOp = asMap(documentPath.get("delete"));
        assertProtectedOptionalAuth(deleteDocOp);
        assertThat(asMap(deleteDocOp.get("responses"))).containsKeys("204", "400", "401", "403", "404");

        // --- schemas ---
        Map<String, Object> schemas = mapAt(root, "components", "schemas");
        assertThat(schemas).containsKeys(
                "IngestJsonRequest",
                "IngestMultipartRequest",
                "IngestResponse",
                "QueryRequest",
                "QueryResponse",
                "Source",
                "Document",
                "HealthResponse",
                "Problem"
        );

        Map<String, Object> ingestJson = mapAt(root, "components", "schemas", "IngestJsonRequest");
        assertThat(ingestJson.get("additionalProperties")).isEqualTo(false);
        assertThat(asList(ingestJson.get("required"))).containsExactly("text");
        Map<String, Object> ingestJsonProps = asMap(ingestJson.get("properties"));
        assertThat(ingestJsonProps).containsOnlyKeys("text", "filename", "doc_id", "metadata");
        assertThat(asMap(ingestJsonProps.get("filename")).get("default")).isEqualTo("notes.md");
        assertThat(asMap(ingestJsonProps.get("doc_id")).get("pattern")).isEqualTo("^[A-Za-z0-9._-]{1,64}$");
        assertThat(asMap(ingestJsonProps.get("metadata")).get("type")).isEqualTo("object");

        Map<String, Object> multipartSchema = mapAt(root, "components", "schemas", "IngestMultipartRequest");
        assertThat(multipartSchema.get("additionalProperties")).isEqualTo(false);
        assertThat(asList(multipartSchema.get("required"))).containsExactly("file");
        assertThat(asMap(multipartSchema.get("properties"))).containsOnlyKeys("file", "doc_id", "metadata");
        assertThat(asMap(asMap(multipartSchema.get("properties")).get("metadata")).get("type"))
                .isEqualTo("string");

        Map<String, Object> ingestResponse = mapAt(root, "components", "schemas", "IngestResponse");
        assertThat(asList(ingestResponse.get("required")))
                .containsExactlyInAnyOrder("doc_id", "filename", "status", "chunks", "created");
        assertThat(asMap(ingestResponse.get("properties"))).containsOnlyKeys(
                "doc_id", "filename", "status", "chunks", "created"
        );
        assertThat(asList(mapAt(root, "components", "schemas", "IngestResponse", "properties", "status")
                .get("enum"))).containsExactly("ready");

        Map<String, Object> queryRequest = mapAt(root, "components", "schemas", "QueryRequest");
        assertThat(queryRequest.get("additionalProperties")).isEqualTo(false);
        assertThat(asList(queryRequest.get("required"))).containsExactly("question");
        Map<String, Object> queryProps = asMap(queryRequest.get("properties"));
        assertThat(queryProps).containsOnlyKeys(
                "question", "top_k", "mode", "doc_ids", "metadata_filters",
                "vector_weight", "bm25_weight", "rerank", "rerank_lambda", "stream"
        );
        Map<String, Object> streamProps = asMap(queryProps.get("stream"));
        assertThat(streamProps.get("type")).isEqualTo("boolean");
        assertThat(streamProps.get("default")).isEqualTo(false);
        assertThat(String.valueOf(streamProps.get("description")).toLowerCase())
                .contains("sse")
                .contains("event");
        Map<String, Object> query200 = asMap(asMap(asMap(
                mapAt(root, "paths", "/v1/query").get("post")).get("responses")).get("200"));
        Map<String, Object> query200Content = asMap(query200.get("content"));
        assertThat(query200Content).containsKeys("application/json", "text/event-stream");
        assertThat(String.valueOf(query200.get("description")).toLowerCase())
                .contains("stream")
                .contains("sources")
                .contains("delta")
                .contains("done")
                .contains("error");
        assertThat(asMap(queryProps.get("question")).get("maxLength")).isEqualTo(4000);
        assertThat(asMap(queryProps.get("question")).get("minLength")).isEqualTo(1);
        assertThat(asMap(queryProps.get("top_k")).get("default")).isEqualTo(5);
        assertThat(String.valueOf(asMap(queryProps.get("top_k")).get("description")).toLowerCase())
                .contains("clamp");
        assertThat(asList(asMap(queryProps.get("mode")).get("enum")))
                .containsExactly("hybrid", "vector", "bm25");
        assertThat(asMap(queryProps.get("doc_ids")).get("maxItems")).isEqualTo(100);
        assertThat(asMap(asMap(queryProps.get("doc_ids")).get("items")).get("maxLength")).isEqualTo(64);
        Map<String, Object> filterProps = asMap(queryProps.get("metadata_filters"));
        assertThat(filterProps.get("type")).isEqualTo("object");
        assertThat(filterProps.get("maxProperties")).isEqualTo(32);
        assertThat(asMap(filterProps.get("additionalProperties")).get("maxLength")).isEqualTo(256);
        for (String weightField : List.of("vector_weight", "bm25_weight")) {
            Map<String, Object> weightProps = asMap(queryProps.get(weightField));
            assertThat(weightProps.get("type")).isEqualTo("number");
            assertThat(weightProps.get("minimum")).isEqualTo(0);
            assertThat(weightProps.get("maximum")).isEqualTo(100);
            assertThat(weightProps.get("default")).isEqualTo(1.0);
        }
        Map<String, Object> rerankProps = asMap(queryProps.get("rerank"));
        assertThat(rerankProps.get("type")).isEqualTo("string");
        assertThat(asList(rerankProps.get("enum"))).containsExactly("none", "mmr");
        assertThat(rerankProps.get("default")).isEqualTo("none");
        Map<String, Object> lambdaProps = asMap(queryProps.get("rerank_lambda"));
        assertThat(lambdaProps.get("type")).isEqualTo("number");
        assertThat(lambdaProps.get("minimum")).isEqualTo(0);
        assertThat(lambdaProps.get("maximum")).isEqualTo(1);
        assertThat(lambdaProps.get("default")).isEqualTo(0.7);

        Map<String, Object> queryResponse = mapAt(root, "components", "schemas", "QueryResponse");
        assertThat(asList(queryResponse.get("required")))
                .containsExactlyInAnyOrder("answer", "model", "mode", "sources");
        assertThat(asMap(queryResponse.get("properties"))).containsOnlyKeys("answer", "model", "mode", "sources");
        assertRefSchema(asMap(asMap(asMap(queryResponse.get("properties")).get("sources")).get("items")), "Source");

        Map<String, Object> source = mapAt(root, "components", "schemas", "Source");
        assertThat(asMap(source.get("properties"))).containsOnlyKeys(
                "citation_id", "doc_id", "filename", "chunk_index", "snippet", "score"
        );
        assertThat(asList(source.get("required")))
                .containsExactlyInAnyOrder("citation_id", "doc_id", "filename", "chunk_index", "snippet", "score");

        Map<String, Object> document = mapAt(root, "components", "schemas", "Document");
        Map<String, Object> documentProps = asMap(document.get("properties"));
        assertThat(documentProps).containsOnlyKeys(
                "doc_id", "filename", "content_type", "size_bytes", "status", "chunk_count", "created_at", "metadata"
        );
        assertThat(asList(document.get("required"))).contains("metadata");
        assertThat(asMap(documentProps.get("metadata")).get("type")).isEqualTo("object");
        assertThat(documentProps).doesNotContainKey("error_message");
        assertThat(asList(asMap(documentProps.get("status")).get("enum")))
                .containsExactly("ready", "processing", "failed");

        Map<String, Object> health = mapAt(root, "components", "schemas", "HealthResponse");
        assertThat(asMap(health.get("properties"))).containsOnlyKeys("status", "documents", "chunks");
        assertThat(asList(health.get("required"))).containsExactlyInAnyOrder("status", "documents", "chunks");

        Map<String, Object> problem = mapAt(root, "components", "schemas", "Problem");
        assertThat(asMap(problem.get("properties"))).containsKeys(
                "type", "title", "status", "detail", "code", "request_id", "instance"
        );
        assertThat(asList(problem.get("required"))).containsExactlyInAnyOrder(
                "type", "title", "status", "detail", "code", "request_id", "instance"
        );

        // --- security schemes ---
        Map<String, Object> schemes = mapAt(root, "components", "securitySchemes");
        assertThat(schemes).containsKeys("bearerAuth", "apiKeyAuth");
        Map<String, Object> bearer = asMap(schemes.get("bearerAuth"));
        assertThat(bearer.get("type")).isEqualTo("http");
        assertThat(bearer.get("scheme")).isEqualTo("bearer");
        Map<String, Object> apiKey = asMap(schemes.get("apiKeyAuth"));
        assertThat(apiKey.get("type")).isEqualTo("apiKey");
        assertThat(apiKey.get("in")).isEqualTo("header");
        assertThat(apiKey.get("name")).isEqualTo("X-API-Key");

        // --- shared error responses and general lint ---
        Map<String, Object> sharedResponses = mapAt(root, "components", "responses");
        assertThat(sharedResponses).isNotEmpty();
        for (Map.Entry<String, Object> entry : sharedResponses.entrySet()) {
            Map<String, Object> response = asMap(entry.getValue());
            assertThat(response.get("description")).as("response %s description", entry.getKey()).isNotNull();
            if (entry.getKey().startsWith("OpenAi")) {
                assertOpenAiErrorContent(response, entry.getKey());
            } else {
                assertProblemContent(response, entry.getKey());
            }
        }
        for (Map.Entry<String, Object> pathEntry : paths.entrySet()) {
            Map<String, Object> pathItem = asMap(pathEntry.getValue());
            boolean openAiPath = "/v1/embeddings".equals(pathEntry.getKey())
                    || "/v1/chat/completions".equals(pathEntry.getKey())
                    || "/v1/models".equals(pathEntry.getKey())
                    || pathEntry.getKey().startsWith("/v1/models/");
            for (String method : List.of("get", "post", "put", "patch", "delete")) {
                Object operationValue = pathItem.get(method);
                if (operationValue == null) {
                    continue;
                }
                Map<String, Object> operation = asMap(operationValue);
                assertThat(operation.get("operationId")).as("%s %s operationId", method, pathEntry.getKey())
                        .isInstanceOf(String.class);
                Map<String, Object> responses = asMap(operation.get("responses"));
                assertThat(responses).isNotEmpty();
                for (Map.Entry<String, Object> responseEntry : responses.entrySet()) {
                    assertThat(responseEntry.getKey()).matches("\\d{3}");
                    Object responseValue = responseEntry.getValue();
                    boolean healthDegraded = "/v1/health".equals(pathEntry.getKey())
                            && "get".equals(method)
                            && "503".equals(responseEntry.getKey());
                    boolean readinessNotReady = "/readyz".equals(pathEntry.getKey())
                            && "get".equals(method)
                            && "503".equals(responseEntry.getKey());
                    if (!healthDegraded && !readinessNotReady && (responseEntry.getKey().startsWith("4")
                            || responseEntry.getKey().startsWith("5"))) {
                        if (responseValue instanceof Map<?, ?> map && map.containsKey("$ref")) {
                            String ref = String.valueOf(map.get("$ref"));
                            assertThat(ref).startsWith("#/components/responses/");
                            if (openAiPath) {
                                assertOpenAiErrorContent(asMap(resolveRef(root, ref)), responseEntry.getKey());
                            } else {
                                assertProblemContent(asMap(resolveRef(root, ref)), responseEntry.getKey());
                            }
                        } else {
                            if (openAiPath) {
                                assertOpenAiErrorContent(asMap(responseValue), responseEntry.getKey());
                            } else {
                                assertProblemContent(asMap(responseValue), responseEntry.getKey());
                            }
                        }
                    }
                }
            }
        }

        // --- limits / contract text ---
        String lower = raw.toLowerCase();
        assertThat(lower)
                .contains("64 kib")
                .contains("20 mib")
                .contains("21 mib")
                .contains("25 mib")
                .contains("4000")
                .contains("1000 chunks")
                .contains("rfc 9457")
                .contains("cors")
                .contains("rag_cors_allowed_origins")
                .contains("rag_cors_max_age_seconds")
                .contains("rag_stream_timeout_ms")
                .contains("disabled by default")
                .contains("webhooks")
                .doesNotContain("no cors headers are sent")
                .contains("rag_api_keys")
                .contains("tenant")
                .contains("lacks required permission")
                .contains("aggregate")
                .contains("admin")
                .contains("metadata")
                .contains("mmr")
                .contains("x-total-count")
                .contains("link")
                .contains("cursor");

        // 403 Forbidden documents both host/origin guards and RBAC permission denial.
        Map<String, Object> forbidden = mapAt(root, "components", "responses", "Forbidden");
        assertThat(String.valueOf(forbidden.get("description")))
                .contains("forbidden")
                .contains("permission");
    }

    @Test
    void specCoversReadinessNotAcceptableModelsAndDeleteDriftFixes() throws Exception {
        String raw = fetchSpec();
        Map<String, Object> root = asMap(new Yaml().load(raw));
        assertRefsResolve(root, root);
        Map<String, Object> paths = asMap(root.get("paths"));

        Map<String, Object> readyPath = mapAt(root, "paths", "/readyz");
        Map<String, Object> readyOp = asMap(readyPath.get("get"));
        assertThat(asList(readyOp.get("security"))).isEmpty();
        assertThat(asMap(readyOp.get("responses"))).containsKeys("200", "503");
        assertJsonRefSchema(readyPath, "get", "200", "ReadinessResponse");
        assertJsonRefSchema(readyPath, "get", "503", "ReadinessResponse");
        Map<String, Object> readiness = mapAt(root, "components", "schemas", "ReadinessResponse");
        assertThat(asMap(readiness.get("properties"))).containsKeys("status", "reasons");
        assertThat(asList(asMap(asMap(readiness.get("properties")).get("status")).get("enum")))
                .containsExactly("ready", "not_ready");

        Map<String, Object> sharedResponses = mapAt(root, "components", "responses");
        assertThat(sharedResponses).containsKeys("NotAcceptable", "OpenAiNotAcceptable");
        assertThat(asMap(asMap(sharedResponses.get("NotAcceptable")).get("content")))
                .containsKey("application/problem+json");
        assertThat(asMap(asMap(sharedResponses.get("OpenAiNotAcceptable")).get("content")))
                .containsKey("application/json");

        for (String path : List.of("/v1/ingest", "/v1/ingest/jobs", "/v1/query", "/v1/documents")) {
            Map<String, Object> op = asMap(asMap(paths.get(path)).get(path.equals("/v1/documents") ? "get" : "post"));
            Map<String, Object> responses = asMap(op.get("responses"));
            assertThat(responses).as(path).containsKey("406");
            assertThat(asMap(responses.get("406")).get("$ref"))
                    .as(path).isEqualTo("#/components/responses/NotAcceptable");
        }
        for (String path : List.of("/v1/embeddings", "/v1/chat/completions")) {
            Map<String, Object> responses = asMap(asMap(asMap(paths.get(path)).get("post")).get("responses"));
            assertThat(responses).as(path).containsKey("406");
            assertThat(asMap(responses.get("406")).get("$ref"))
                    .as(path).isEqualTo("#/components/responses/OpenAiNotAcceptable");
        }
        Map<String, Object> modelsResponses = asMap(asMap(mapAt(root, "paths", "/v1/models").get("get")).get("responses"));
        assertThat(modelsResponses).doesNotContainKeys("429", "503");
        assertThat(modelsResponses).containsKey("406");
        assertThat(asMap(modelsResponses.get("406")).get("$ref"))
                .isEqualTo("#/components/responses/OpenAiNotAcceptable");

        Map<String, Object> deleteOp = asMap(mapAt(root, "paths", "/v1/documents/{doc_id}").get("delete"));
        assertThat(asMap(deleteOp.get("responses"))).containsKey("500");
        assertThat(asMap(deleteOp.get("responses"))).doesNotContainKey("409");

        Map<String, Object> jobError = mapAt(root, "components", "schemas", "IngestJobError");
        assertThat(asList(asMap(asMap(jobError.get("properties")).get("code")).get("enum")))
                .contains("unsupported_media_type", "unprocessable_entity");

        String queryDescription = String.valueOf(
                asMap(asMap(mapAt(root, "paths", "/v1/query").get("post")).get("responses")).get("200")).toLowerCase();
        assertThat(queryDescription).contains("sources", "delta", "done", "error");
        String chatDescription = String.valueOf(
                asMap(mapAt(root, "paths", "/v1/chat/completions").get("post")).get("description")).toLowerCase();
        assertThat(chatDescription).contains("delta", "done", "error");
    }

    @Test
    void specCoversAsyncIngestJobsEndpointsHeadersAndSchemas() throws Exception {
        String raw = fetchSpec();
        assertThat(raw)
                .contains("/v1/ingest/jobs")
                .contains("Idempotency-Key")
                .contains("Idempotent-Replayed")
                .contains("RAG_ASYNC_INGEST_WORKERS")
                .contains("RAG_JOB_RETENTION_HOURS")
                .contains("async ingest queue full")
                .contains("Retry-After: 5");
        Object loaded = new Yaml().load(raw);
        Map<String, Object> root = asMap(loaded);
        assertRefsResolve(root, root);

        Map<String, Object> paths = asMap(root.get("paths"));
        assertThat(paths).containsKeys("/v1/ingest/jobs", "/v1/ingest/jobs/{job_id}");

        Map<String, Object> jobsPath = mapAt(root, "paths", "/v1/ingest/jobs");
        Map<String, Object> postOp = asMap(jobsPath.get("post"));
        assertProtectedOptionalAuth(postOp);
        Map<String, Object> postContent = asMap(asMap(postOp.get("requestBody")).get("content"));
        assertThat(postContent).containsKeys("application/json", "multipart/form-data");
        assertRefSchema(asMap(asMap(postContent.get("application/json")).get("schema")), "IngestJsonRequest");
        assertRefSchema(asMap(asMap(postContent.get("multipart/form-data")).get("schema")), "IngestMultipartRequest");
        assertThat(asMap(postOp.get("responses"))).containsKeys(
                "200", "202", "400", "401", "403", "409", "413", "415", "422", "429", "503"
        );
        assertJsonRefSchema(jobsPath, "post", "202", "IngestJobResponse");
        assertJsonRefSchema(jobsPath, "post", "200", "IngestJobResponse");
        Map<String, Object> acceptedResponse = asMap(asMap(postOp.get("responses")).get("202"));
        Map<String, Object> acceptedHeaders = asMap(acceptedResponse.get("headers"));
        assertThat(acceptedHeaders).containsKey("Location");
        // Idempotent-Replayed is present only on the 200 replay response.
        assertThat(acceptedHeaders).doesNotContainKey("Idempotent-Replayed");
        Map<String, Object> replayResponse = asMap(asMap(postOp.get("responses")).get("200"));
        Map<String, Object> replayHeaders = asMap(replayResponse.get("headers"));
        assertThat(replayHeaders).containsKeys("Location", "Idempotent-Replayed");
        List<Object> postParams = asList(postOp.get("parameters"));
        Map<String, Object> idemParam = postParams.stream()
                .map(V1OpenApiTest::asMap)
                .filter(param -> "Idempotency-Key".equals(param.get("name")))
                .findFirst()
                .orElseThrow();
        assertThat(idemParam.get("in")).isEqualTo("header");
        assertThat(idemParam.get("required")).isEqualTo(false);

        Map<String, Object> jobPath = mapAt(root, "paths", "/v1/ingest/jobs/{job_id}");
        List<Object> jobParams = asList(jobPath.get("parameters"));
        assertThat(jobParams).hasSize(1);
        Map<String, Object> jobIdParam = asMap(jobParams.get(0));
        assertThat(jobIdParam.get("name")).isEqualTo("job_id");
        assertThat(jobIdParam.get("in")).isEqualTo("path");
        assertThat(jobIdParam.get("required")).isEqualTo(true);
        assertThat(asMap(jobIdParam.get("schema")).get("pattern"))
                .isEqualTo("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
        assertThat(asMap(jobIdParam.get("schema")).get("maxLength")).isEqualTo(36);
        Map<String, Object> getOp = asMap(jobPath.get("get"));
        assertProtectedOptionalAuth(getOp);
        assertThat(asMap(getOp.get("responses"))).containsKeys("200", "400", "401", "403", "404");
        assertJsonRefSchema(jobPath, "get", "200", "IngestJobResponse");

        Map<String, Object> jobResponse = mapAt(root, "components", "schemas", "IngestJobResponse");
        assertThat(asMap(jobResponse.get("properties"))).containsOnlyKeys(
                "job_id", "status", "stage", "doc_id", "filename",
                "created", "chunks", "error", "created_at", "updated_at"
        );
        assertThat(asList(mapAt(root, "components", "schemas", "IngestJobResponse", "properties", "status")
                .get("enum"))).containsExactly("queued", "running", "succeeded", "failed");
        assertThat(asList(mapAt(root, "components", "schemas", "IngestJobResponse", "properties", "stage")
                .get("enum"))).containsExactly("parse", "chunk", "embed", "index", null);
        Map<String, Object> errorProp = mapAt(root, "components", "schemas", "IngestJobResponse", "properties", "error");
        assertThat(asList(errorProp.get("anyOf"))).hasSize(2);
        assertRefSchema(asMap(asList(errorProp.get("anyOf")).get(0)), "IngestJobError");

        Map<String, Object> jobError = mapAt(root, "components", "schemas", "IngestJobError");
        assertThat(asMap(jobError.get("properties"))).containsOnlyKeys("code", "message");
        assertThat(asList(jobError.get("required"))).containsExactlyInAnyOrder("code", "message");
    }

    @Test
    void specCoversOpenAiCompatibilityCorsAndStreaming() throws Exception {
        String raw = fetchSpec();
        Map<String, Object> root = asMap(new Yaml().load(raw));
        assertRefsResolve(root, root);
        Map<String, Object> paths = asMap(root.get("paths"));
        Map<String, Object> schemas = mapAt(root, "components", "schemas");

        // --- embeddings ---
        Map<String, Object> embeddingsPath = mapAt(root, "paths", "/v1/embeddings");
        Map<String, Object> embeddingsOp = asMap(embeddingsPath.get("post"));
        assertProtectedOptionalAuth(embeddingsOp);
        assertThat(String.valueOf(embeddingsOp.get("description")))
                .contains("Permission: query")
                .contains("encoding_format")
                .contains("dimensions");
        Map<String, Object> embeddingsRequestBody = asMap(embeddingsOp.get("requestBody"));
        Map<String, Object> embeddingsRequestContent = asMap(embeddingsRequestBody.get("content"));
        assertRefSchema(asMap(asMap(embeddingsRequestContent.get("application/json")).get("schema")),
                "EmbeddingRequest");
        assertThat(asMap(embeddingsOp.get("responses"))).containsKeys(
                "200", "400", "401", "403", "405", "413", "415", "429", "500", "502", "503"
        );
        assertJsonRefSchema(embeddingsPath, "post", "200", "EmbeddingResponse");
        Map<String, Object> embeddingRequest = mapAt(root, "components", "schemas", "EmbeddingRequest");
        assertThat(embeddingRequest.get("additionalProperties")).isEqualTo(false);
        assertThat(asList(embeddingRequest.get("required"))).containsExactly("input");
        Map<String, Object> embeddingReqProps = asMap(embeddingRequest.get("properties"));
        assertThat(embeddingReqProps).containsOnlyKeys("model", "input", "encoding_format", "dimensions", "user");
        assertThat(asList(asMap(embeddingReqProps.get("input")).get("oneOf"))).hasSize(2);
        assertThat(asList(asMap(embeddingReqProps.get("encoding_format")).get("enum"))).containsExactly("float");
        Map<String, Object> embeddingResponse = mapAt(root, "components", "schemas", "EmbeddingResponse");
        assertThat(asList(embeddingResponse.get("required"))).containsExactly("object", "data", "model");
        assertThat(asMap(embeddingResponse.get("properties"))).containsKeys("object", "data", "model", "usage");
        assertThat(asMap(embeddingResponse.get("properties")).get("usage")).isNotNull();

        // --- chat completions ---
        Map<String, Object> chatPath = mapAt(root, "paths", "/v1/chat/completions");
        Map<String, Object> chatOp = asMap(chatPath.get("post"));
        assertProtectedOptionalAuth(chatOp);
        assertThat(String.valueOf(chatOp.get("description")))
                .contains("Permission: query")
                .contains("ignored")
                .contains("chat.completion.chunk")
                .contains("[DONE]")
                .contains("upstream_unavailable")
                .contains("ragv2");
        assertThat(asMap(chatOp.get("responses"))).containsKeys(
                "200", "400", "401", "403", "405", "413", "415", "429", "500", "502", "503"
        );
        Map<String, Object> chat200 = asMap(asMap(chatOp.get("responses")).get("200"));
        assertThat(asMap(chat200.get("headers"))).containsKey("X-Accel-Buffering");
        Map<String, Object> chat200Content = asMap(chat200.get("content"));
        assertThat(chat200Content).containsKeys("application/json", "text/event-stream");
        assertRefSchema(asMap(asMap(chat200Content.get("application/json")).get("schema")), "ChatCompletionResponse");
        assertThat(asMap(asMap(chat200Content.get("text/event-stream")).get("schema")).get("type"))
                .isEqualTo("string");

        Map<String, Object> chatRequest = mapAt(root, "components", "schemas", "ChatCompletionRequest");
        assertThat(chatRequest.get("additionalProperties")).isEqualTo(false);
        assertThat(asList(chatRequest.get("required"))).containsExactly("messages");
        Map<String, Object> chatReqProps = asMap(chatRequest.get("properties"));
        assertThat(chatReqProps).containsOnlyKeys(
                "model", "messages", "stream", "stream_options", "temperature", "top_p",
                "max_tokens", "max_completion_tokens", "presence_penalty", "frequency_penalty",
                "seed", "stop", "user", "n"
        );
        assertThat(asMap(chatReqProps.get("messages")).get("minItems")).isEqualTo(1);
        assertThat(asMap(chatReqProps.get("messages")).get("maxItems")).isEqualTo(32);
        assertThat(asMap(chatReqProps.get("stream")).get("default")).isEqualTo(false);
        assertThat(asList(asMap(chatReqProps.get("n")).get("enum"))).containsExactly(1);
        assertThat(String.valueOf(asMap(chatReqProps.get("seed")).get("minimum"))).isEqualTo("-9223372036854775808");
        assertThat(String.valueOf(asMap(chatReqProps.get("seed")).get("maximum"))).isEqualTo("9223372036854775807");
        assertThat(String.valueOf(chatRequest.get("description"))).contains("tools").contains("History");

        Map<String, Object> chatMessage = mapAt(root, "components", "schemas", "ChatMessage");
        assertThat(asMap(chatMessage.get("properties"))).containsOnlyKeys("role", "content");
        assertThat(asList(chatMessage.get("required"))).containsExactly("role", "content");
        assertThat(asList(asMap(asMap(chatMessage.get("properties")).get("role")).get("enum")))
                .containsExactly("system", "user", "assistant");
        assertThat(asMap(asMap(chatMessage.get("properties")).get("content")).get("maxLength")).isEqualTo(32000);

        Map<String, Object> chatResponse = mapAt(root, "components", "schemas", "ChatCompletionResponse");
        assertThat(asList(chatResponse.get("required")))
                .containsExactly("id", "object", "created", "model", "choices");
        assertThat(asMap(chatResponse.get("properties"))).containsKeys("id", "object", "created", "model", "choices", "usage");
        Map<String, Object> chatChunk = mapAt(root, "components", "schemas", "ChatCompletionChunk");
        assertThat(asList(chatChunk.get("required")))
                .containsExactly("id", "object", "created", "model", "choices");
        assertThat(String.valueOf(asMap(chatChunk.get("properties")).get("model")).toLowerCase())
                .contains("requested")
                .contains("ragv2");
        Map<String, Object> chatDelta = mapAt(root, "components", "schemas", "ChatDelta");
        assertThat(chatDelta.containsKey("required")).isFalse();
        Map<String, Object> chunkChoice = mapAt(root, "components", "schemas", "ChatChunkChoice");
        Map<String, Object> finishReason = asMap(asMap(chunkChoice.get("properties")).get("finish_reason"));
        assertThat(asList(finishReason.get("type"))).containsExactly("string", "null");

        // --- models ---
        Map<String, Object> modelsPath = mapAt(root, "paths", "/v1/models");
        Map<String, Object> modelsOp = asMap(modelsPath.get("get"));
        assertProtectedOptionalAuth(modelsOp);
        assertThat(String.valueOf(modelsOp.get("description")))
                .contains("Permission: read")
                .contains("ragv2")
                .contains("unreachable");
        assertThat(asMap(modelsOp.get("responses"))).containsKeys("200", "401", "403", "405", "406", "500");
        assertJsonRefSchema(modelsPath, "get", "200", "ModelList");
        Map<String, Object> modelList = mapAt(root, "components", "schemas", "ModelList");
        assertThat(asList(modelList.get("required"))).containsExactly("object", "data");
        Map<String, Object> modelEntry = mapAt(root, "components", "schemas", "ModelEntry");
        assertThat(asList(modelEntry.get("required")))
                .containsExactly("id", "object", "created", "owned_by");
        assertThat(asList(asMap(asMap(modelEntry.get("properties")).get("owned_by")).get("enum")))
                .containsExactly("hybrid-rag-engine-v2");

        // --- error envelope ---
        Map<String, Object> openAiError = mapAt(root, "components", "schemas", "OpenAiError");
        assertThat(asList(openAiError.get("required"))).containsExactly("error");
        Map<String, Object> errorObj = asMap(asMap(openAiError.get("properties")).get("error"));
        assertThat(asList(errorObj.get("required")))
                .containsExactly("message", "type", "param", "code");
        assertThat(asList(asMap(asMap(errorObj.get("properties")).get("type")).get("enum")))
                .containsExactly("invalid_request_error", "rate_limit_error", "server_error");
        assertThat(asMap(asMap(errorObj.get("properties")).get("param")).get("type")).isEqualTo("null");

        // --- CORS/streaming metadata ---
        Map<String, Object> info = asMap(root.get("info"));
        String infoDescription = String.valueOf(info.get("description"));
        assertThat(infoDescription)
                .contains("RAG_CORS_ALLOWED_ORIGINS")
                .contains("RAG_CORS_MAX_AGE_SECONDS")
                .contains("RAG_STREAM_TIMEOUT_MS")
                .contains("disabled by default")
                .contains("forbidden_origin")
                .contains("OpenAI-compatible endpoints");
        Map<String, Object> openAiBadRequest = mapAt(root, "components", "responses", "OpenAiBadRequest");
        assertOpenAiErrorContent(openAiBadRequest, "OpenAiBadRequest");

        // --- ingest upstream mapping descriptions ---
        Map<String, Object> unsupportedMediaType =
                mapAt(root, "components", "responses", "UnsupportedMediaType");
        assertThat(String.valueOf(unsupportedMediaType.get("description")))
                .contains("/v1/ingest", "Unsupported file type.");
        Map<String, Object> unprocessableEntity =
                mapAt(root, "components", "responses", "UnprocessableEntity");
        assertThat(String.valueOf(unprocessableEntity.get("description")))
                .contains("/v1/ingest", "The document could not be parsed.", "demo mode");
    }

    private static void assertProtectedOptionalAuth(Map<String, Object> operation) {
        List<Object> security = asList(operation.get("security"));
        boolean bearer = false;
        boolean apiKey = false;
        boolean optional = false;
        for (Object entry : security) {
            Map<String, Object> requirement = asMap(entry);
            if (requirement.containsKey("bearerAuth")) {
                bearer = true;
            }
            if (requirement.containsKey("apiKeyAuth")) {
                apiKey = true;
            }
            if (requirement.isEmpty()) {
                optional = true;
            }
        }
        assertThat(bearer).as("bearerAuth security").isTrue();
        assertThat(apiKey).as("apiKeyAuth security").isTrue();
        assertThat(optional).as("optional auth requirement documented").isTrue();
    }

    private static void assertRefSchema(Map<String, Object> schema, String expectedName) {
        assertThat(schema.get("$ref")).isEqualTo("#/components/schemas/" + expectedName);
    }

    private static void assertJsonRefSchema(
            Map<String, Object> pathItem,
            String method,
            String status,
            String schemaName
    ) {
        Map<String, Object> operation = asMap(pathItem.get(method));
        Object responseValue = asMap(operation.get("responses")).get(status);
        Map<String, Object> response = asMap(responseValue);
        assertThat(response).doesNotContainKey("$ref");
        Map<String, Object> content = asMap(response.get("content"));
        Map<String, Object> json = asMap(content.get("application/json"));
        assertRefSchema(asMap(json.get("schema")), schemaName);
    }

    private static void assertProblemContent(Map<String, Object> response, String status) {
        Map<String, Object> content = asMap(response.get("content"));
        Map<String, Object> problem = asMap(content.get("application/problem+json"));
        assertRefSchema(asMap(problem.get("schema")), "Problem");
        assertThat(response.get("description")).isNotNull();
        assertThat(status).isNotBlank();
    }

    private static void assertOpenAiErrorContent(Map<String, Object> response, String status) {
        Map<String, Object> content = asMap(response.get("content"));
        Map<String, Object> json = asMap(content.get("application/json"));
        assertThat(content).doesNotContainKey("application/problem+json");
        assertRefSchema(asMap(json.get("schema")), "OpenAiError");
        assertThat(response.get("description")).isNotNull();
        assertThat(status).isNotBlank();
    }

    private static Object resolveRef(Object root, String ref) {
        assertThat(ref).startsWith("#/");
        Object current = root;
        for (String rawPart : ref.substring(2).split("/")) {
            String part = rawPart.replace("~1", "/").replace("~0", "~");
            assertThat(current).as("resolving %s at %s", ref, part).isInstanceOf(Map.class);
            Map<String, Object> map = asMap(current);
            assertThat(map).as("resolving %s key %s", ref, part).containsKey(part);
            current = map.get(part);
        }
        return current;
    }

    private static void assertRefsResolve(Object node, Object root) {
        if (node instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if ("$ref".equals(entry.getKey())) {
                    assertThat(entry.getValue()).isInstanceOf(String.class);
                    String ref = (String) entry.getValue();
                    assertThat(ref).startsWith("#/");
                    assertThat(resolveRef(root, ref)).as("ref %s", ref).isNotNull();
                } else if (entry.getValue() != null) {
                    assertRefsResolve(entry.getValue(), root);
                }
            }
        } else if (node instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    assertRefsResolve(item, root);
                }
            }
        }
    }
}
