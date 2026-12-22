package com.ragv2.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.config.TimeoutProperties;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.model.UpstreamServiceException;
import com.ragv2.gateway.repository.DocumentRepository;
import com.ragv2.gateway.service.IngestConcurrencyGuard;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:v1_api_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local",
        "rag.limits.rate-limit-query-per-minute=10000",
        "rag.limits.rate-limit-ingest-per-minute=10000",
        "rag.limits.rate-limit-auth-failures-per-minute=10000"
})
class V1ApiTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DocumentRepository documentRepository;

    @Autowired
    private IngestConcurrencyGuard ingestConcurrencyGuard;

    @Autowired
    private TimeoutProperties timeoutProperties;

    @MockitoBean
    private AiPythonClient aiPythonClient;

    @MockitoBean
    private EngineRustClient engineRustClient;

    @BeforeEach
    void setUp() {
        jdbcTemplate.update("DELETE FROM documents");
        stubSuccessfulParse();
        lenient().when(engineRustClient.chunk(any())).thenAnswer(invocation -> {
            Dtos.ChunkRequest request = invocation.getArgument(0);
            List<Dtos.ChunkItem> items = List.of(new Dtos.ChunkItem(
                    request.docId() + "#chunk-0",
                    0,
                    request.text(),
                    0,
                    request.text().length()
            ));
            return new Dtos.ChunkResponse(items);
        });
        lenient().when(aiPythonClient.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            List<List<Double>> vectors = texts.stream().map(ignored -> List.of(1.0, 0.0)).toList();
            return new Dtos.EmbedResponse(vectors, "fake-embed", 2);
        });
        lenient().when(engineRustClient.index(any())).thenAnswer(invocation -> {
            Dtos.IndexRequest request = invocation.getArgument(0);
            return new Dtos.IndexResponse(
                    request.docId(),
                    request.chunks().size(),
                    request.chunks().size(),
                    request.dim()
            );
        });
        lenient().when(engineRustClient.deleteDocument(anyString(), anyString()))
                .thenAnswer(invocation -> new Dtos.DeleteIndexResponse(invocation.getArgument(1), 1));
        lenient().when(engineRustClient.search(any()))
                .thenReturn(new Dtos.SearchResponse(List.of()));
    }

    private void stubSuccessfulParse() {
        doAnswer(invocation -> {
            String filename = invocation.getArgument(0);
            byte[] bytes = invocation.getArgument(1);
            String text = new String(bytes, StandardCharsets.UTF_8);
            return new Dtos.ParseResponse(filename, text, text.length(), null);
        }).when(aiPythonClient).parse(anyString(), any(byte[].class));
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private JsonNode postJson(String path, String body, int expectedStatus) throws Exception {
        MvcResult result = mockMvc.perform(post(path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().is(expectedStatus))
                .andReturn();
        return MAPPER.readTree(result.getResponse().getContentAsString());
    }

    @Test
    void healthReturnsMinimalSanitizedBodyAnd503WhenDegraded() throws Exception {
        when(aiPythonClient.health()).thenReturn(Map.of(
                "status", "ok",
                "mode", "demo",
                "api_key_configured", false,
                "chat_url", "http://internal-ai:8001",
                "text_model", "secret-text-model"
        ));
        when(engineRustClient.health()).thenReturn(Map.of(
                "status", "ok",
                "document_count", 3,
                "chunk_count", 7,
                "embedding_dim", 384,
                "error", "raw rust error"
        ));

        MvcResult healthy = mockMvc.perform(get("/v1/health").header("X-Request-Id", "req-health"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().string("X-Request-Id", "req-health"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"))
                .andExpect(jsonPath("$.status").value("ok"))
                .andExpect(jsonPath("$.documents").value(3))
                .andExpect(jsonPath("$.chunks").value(7))
                .andExpect(jsonPath("$.length()").value(3))
                .andReturn();
        JsonNode healthyBody = MAPPER.readTree(healthy.getResponse().getContentAsString());
        assertThat(fieldNames(healthyBody)).containsExactlyInAnyOrder("status", "documents", "chunks");
        assertThat(healthy.getResponse().getContentAsString())
                .doesNotContain("internal-ai")
                .doesNotContain("secret-text-model")
                .doesNotContain("raw rust error")
                .doesNotContain("embedding_dim");

        when(aiPythonClient.health()).thenReturn(Map.of(
                "status", "unreachable",
                "error", "secret http://internal-ai:8001/down"
        ));
        MvcResult degraded = mockMvc.perform(get("/v1/health"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value("degraded"))
                .andExpect(jsonPath("$.documents").value(3))
                .andExpect(jsonPath("$.chunks").value(7))
                .andExpect(jsonPath("$.length()").value(3))
                .andReturn();
        JsonNode degradedBody = MAPPER.readTree(degraded.getResponse().getContentAsString());
        assertThat(fieldNames(degradedBody)).containsExactlyInAnyOrder("status", "documents", "chunks");
        assertThat(degraded.getResponse().getContentAsString())
                .doesNotContain("internal-ai")
                .doesNotContain("secret")
                .doesNotContain("error");
    }

    @Test
    void jsonIngestCreates201WithDefaultsAndUpsertReturns200() throws Exception {
        MvcResult createdResult = mockMvc.perform(post("/v1/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Request-Id", "req-ingest-1")
                        .content("{\"text\":\"Warranty: 12 months.\"}"))
                .andExpect(status().isCreated())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().string("X-Request-Id", "req-ingest-1"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(jsonPath("$.filename").value("notes.md"))
                .andExpect(jsonPath("$.status").value("ready"))
                .andExpect(jsonPath("$.chunks").value(1))
                .andExpect(jsonPath("$.created").value(true))
                .andExpect(jsonPath("$.doc_id").isString())
                .andReturn();

        JsonNode created = MAPPER.readTree(createdResult.getResponse().getContentAsString());
        assertThat(fieldNames(created)).containsExactlyInAnyOrder("doc_id", "filename", "status", "chunks", "created");
        String docId = created.path("doc_id").asText();
        assertThat(docId).matches("^[A-Za-z0-9._-]{1,64}$");

        String upsertBody = "{\"text\":\"Warranty: 24 months.\",\"filename\":\"faq.txt\",\"doc_id\":\"" + docId + "\"}";
        JsonNode updated = postJson("/v1/ingest", upsertBody, 200);
        assertThat(fieldNames(updated)).containsExactlyInAnyOrder("doc_id", "filename", "status", "chunks", "created");
        assertThat(updated.path("doc_id").asText()).isEqualTo(docId);
        assertThat(updated.path("filename").asText()).isEqualTo("faq.txt");
        assertThat(updated.path("status").asText()).isEqualTo("ready");
        assertThat(updated.path("chunks").asInt()).isEqualTo(1);
        assertThat(updated.path("created").asBoolean()).isFalse();

        mockMvc.perform(get("/v1/documents/{docId}", docId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.doc_id").value(docId))
                .andExpect(jsonPath("$.filename").value("faq.txt"))
                .andExpect(jsonPath("$.content_type").value("text/plain"))
                .andExpect(jsonPath("$.size_bytes").isNumber())
                .andExpect(jsonPath("$.status").value("ready"))
                .andExpect(jsonPath("$.chunk_count").value(1))
                .andExpect(jsonPath("$.created_at").isString())
                .andExpect(jsonPath("$.error_message").doesNotExist());

        mockMvc.perform(get("/v1/documents"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].doc_id").value(docId))
                .andExpect(jsonPath("$[0].status").value("ready"))
                .andExpect(jsonPath("$[0].error_message").doesNotExist());

        verify(aiPythonClient).parse(eq("notes.md"), any(byte[].class));
        verify(aiPythonClient).parse(eq("faq.txt"), any(byte[].class));
    }

    @Test
    void ingestJsonStoresMetadataInDocumentResponsesAndReplaceClearsOrUpdatesIt() throws Exception {
        MvcResult createdResult = mockMvc.perform(post("/v1/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"Catalog content\",\"doc_id\":\"meta-json-1\","
                                + "\"metadata\":{\"source\":\"faq\",\"tag\":\"warranty\"}}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.doc_id").value("meta-json-1"))
                .andReturn();
        JsonNode created = MAPPER.readTree(createdResult.getResponse().getContentAsString());
        assertThat(fieldNames(created)).containsExactlyInAnyOrder("doc_id", "filename", "status", "chunks", "created");
        assertThat(created.has("metadata")).isFalse();

        mockMvc.perform(get("/v1/documents/meta-json-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.filename").value("notes.md"))
                .andExpect(jsonPath("$.metadata.source").value("faq"))
                .andExpect(jsonPath("$.metadata.tag").value("warranty"));

        MvcResult listResult = mockMvc.perform(get("/v1/documents"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode listed = MAPPER.readTree(listResult.getResponse().getContentAsString());
        assertThat(listed.get(0).path("metadata").path("source").asText()).isEqualTo("faq");
        assertThat(listed.get(0).path("metadata").path("tag").asText()).isEqualTo("warranty");

        mockMvc.perform(get("/api/documents"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].doc_id").value("meta-json-1"))
                .andExpect(jsonPath("$[0].status").value("READY"))
                .andExpect(jsonPath("$[0].metadata.source").value("faq"))
                .andExpect(jsonPath("$[0].metadata.tag").value("warranty"));

        assertThat(documentRepository.findById("default", "meta-json-1").orElseThrow().metadata())
                .containsEntry("source", "faq")
                .containsEntry("tag", "warranty");

        // Replace without metadata clears stored metadata in H2 and in the index request.
        mockMvc.perform(post("/v1/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"Replacement content\",\"doc_id\":\"meta-json-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.created").value(false));
        MvcResult cleared = mockMvc.perform(get("/v1/documents/meta-json-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.metadata").isMap())
                .andExpect(jsonPath("$.metadata.source").doesNotExist())
                .andReturn();
        assertThat(MAPPER.readTree(cleared.getResponse().getContentAsString()).path("metadata").isEmpty()).isTrue();
        assertThat(documentRepository.findById("default", "meta-json-1").orElseThrow().metadata()).isEmpty();

        // Replace with metadata updates stored metadata.
        mockMvc.perform(post("/v1/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"Third content\",\"doc_id\":\"meta-json-1\","
                                + "\"metadata\":{\"kind\":\"updated\"}}"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/v1/documents/meta-json-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.metadata.kind").value("updated"))
                .andExpect(jsonPath("$.metadata.source").doesNotExist());
        assertThat(documentRepository.findById("default", "meta-json-1").orElseThrow().metadata())
                .containsExactlyEntriesOf(Map.of("kind", "updated"));

        ArgumentCaptor<Dtos.IndexRequest> captor = ArgumentCaptor.forClass(Dtos.IndexRequest.class);
        verify(engineRustClient, times(3)).index(captor.capture());
        List<Dtos.IndexRequest> requests = captor.getAllValues();
        assertThat(requests.get(0).metadata()).containsEntry("source", "faq").containsEntry("tag", "warranty");
        assertThat(requests.get(1).metadata()).isEmpty();
        assertThat(requests.get(2).metadata()).containsExactlyEntriesOf(Map.of("kind", "updated"));
    }

    @Test
    void documentsIncludeEmptyMetadataByDefaultAndTreatJsonNullAsAbsent() throws Exception {
        mockMvc.perform(post("/v1/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"Default metadata\",\"doc_id\":\"meta-default-1\"}"))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/v1/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"Null metadata\",\"doc_id\":\"meta-null-1\",\"metadata\":null}"))
                .andExpect(status().isCreated());

        for (String docId : List.of("meta-default-1", "meta-null-1")) {
            MvcResult detail = mockMvc.perform(get("/v1/documents/{docId}", docId))
                    .andExpect(status().isOk())
                    .andReturn();
            JsonNode doc = MAPPER.readTree(detail.getResponse().getContentAsString());
            assertThat(doc.path("metadata").isObject()).as("docId=%s metadata", docId).isTrue();
            assertThat(doc.path("metadata").isEmpty()).as("docId=%s metadata", docId).isTrue();
            assertThat(doc.has("error_message")).isFalse();
            assertThat(documentRepository.findById("default", docId).orElseThrow().metadata()).isEmpty();
        }

        MvcResult list = mockMvc.perform(get("/v1/documents"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode listed = MAPPER.readTree(list.getResponse().getContentAsString());
        assertThat(listed).hasSize(2);
        for (JsonNode doc : listed) {
            assertThat(doc.path("metadata").isObject()).isTrue();
            assertThat(doc.path("metadata").isEmpty()).isTrue();
        }
        mockMvc.perform(get("/api/documents"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].metadata").isMap());
    }

    @Test
    void ingestJsonRejectsInvalidMetadataBeforeUpstreamCalls() throws Exception {
        List<String> invalidBodies = List.of(
                "{\"text\":\"ok\",\"metadata\":[]}",
                "{\"text\":\"ok\",\"metadata\":\"text\"}",
                "{\"text\":\"ok\",\"metadata\":1}",
                "{\"text\":\"ok\",\"metadata\":true}",
                "{\"text\":\"ok\",\"metadata\":{\"k\":1}}",
                "{\"text\":\"ok\",\"metadata\":{\"k\":true}}",
                "{\"text\":\"ok\",\"metadata\":{\"k\":null}}",
                "{\"text\":\"ok\",\"metadata\":{\"k\":[]}}",
                "{\"text\":\"ok\",\"metadata\":{\"k\":{}}}",
                "{\"text\":\"ok\",\"metadata\":{\"bad key\":\"v\"}}",
                "{\"text\":\"ok\",\"metadata\":{\"k\":\"" + "a".repeat(257) + "\"}}",
                "{\"text\":\"ok\",\"metadata\":{\"k\":\"a\\u0001b\"}}",
                "{\"text\":\"ok\",\"metadata\":{\"k\":\"a\\nb\"}}"
        );
        for (String body : invalidBodies) {
            MvcResult result = mockMvc.perform(post("/v1/ingest")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("validation_error"))
                    .andReturn();
            assertThat(result.getResponse().getContentAsString()).doesNotContain("a".repeat(257));
        }
        verifyNoInteractions(aiPythonClient, engineRustClient);
    }

    @Test
    void multipartIngestAcceptsMetadataJsonStringIncludingNull() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "upload.md", "text/markdown", "Upload body".getBytes(StandardCharsets.UTF_8)
        );
        mockMvc.perform(multipart("/v1/ingest").file(file)
                        .param("doc_id", "mp-meta-ok")
                        .param("metadata", "{\"source\":\"upload\",\"dept\":\"legal\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.doc_id").value("mp-meta-ok"));

        mockMvc.perform(get("/v1/documents/mp-meta-ok"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.metadata.source").value("upload"))
                .andExpect(jsonPath("$.metadata.dept").value("legal"));
        assertThat(documentRepository.findById("default", "mp-meta-ok").orElseThrow().metadata())
                .containsEntry("source", "upload")
                .containsEntry("dept", "legal");

        MockMultipartFile nullMetaFile = new MockMultipartFile(
                "file", "upload-null.md", "text/markdown", "Upload body".getBytes(StandardCharsets.UTF_8)
        );
        mockMvc.perform(multipart("/v1/ingest").file(nullMetaFile)
                        .param("doc_id", "mp-meta-null")
                        .param("metadata", "null"))
                .andExpect(status().isCreated());
        MvcResult nullMeta = mockMvc.perform(get("/v1/documents/mp-meta-null"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.metadata").isMap())
                .andReturn();
        assertThat(MAPPER.readTree(nullMeta.getResponse().getContentAsString()).path("metadata").isEmpty()).isTrue();
    }

    @Test
    void multipartIngestRejectsInvalidMetadataAndUnknownFieldsBeforeUpstreamCalls() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "upload.md", "text/markdown", "Upload body".getBytes(StandardCharsets.UTF_8)
        );
        List<String> invalidMetadata = List.of(
                "",
                "   ",
                "{broken",
                "[]",
                "\"text\"",
                "{\"k\":1}",
                "{\"k\":true}",
                "{\"k\":null}",
                "{\"bad key\":\"x\"}",
                "{\"k\":\"a\\u0001b\"}",
                "{\"k\":\"" + "a".repeat(257) + "\"}"
        );
        for (String metadata : invalidMetadata) {
            mockMvc.perform(multipart("/v1/ingest").file(file).param("metadata", metadata))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("validation_error"));
        }

        mockMvc.perform(multipart("/v1/ingest").file(file)
                        .param("metadata", "{\"k\":\"v\"}")
                        .param("extra", "1"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("validation_error"));

        MockMultipartFile extraFile = new MockMultipartFile(
                "callback_url", null, "text/plain", "http://evil.example".getBytes(StandardCharsets.UTF_8)
        );
        mockMvc.perform(multipart("/v1/ingest").file(file).file(extraFile))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("validation_error"));

        verifyNoInteractions(aiPythonClient, engineRustClient);
    }

    @Test
    void multipartIngestCreatesAndUpsertsDocumentWithDocId() throws Exception {
        MockMultipartFile first = new MockMultipartFile(
                "file",
                "manual.md",
                "text/markdown",
                "# Manual\nWarranty: 12 months.".getBytes(StandardCharsets.UTF_8)
        );
        mockMvc.perform(multipart("/v1/ingest").file(first).param("doc_id", "manual-1"))
                .andExpect(status().isCreated())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.doc_id").value("manual-1"))
                .andExpect(jsonPath("$.filename").value("manual.md"))
                .andExpect(jsonPath("$.status").value("ready"))
                .andExpect(jsonPath("$.chunks").value(1))
                .andExpect(jsonPath("$.created").value(true));

        mockMvc.perform(get("/v1/documents/manual-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content_type").value("text/markdown"))
                .andExpect(jsonPath("$.status").value("ready"));

        MockMultipartFile second = new MockMultipartFile(
                "file",
                "manual.txt",
                "text/plain",
                "New content".getBytes(StandardCharsets.UTF_8)
        );
        mockMvc.perform(multipart("/v1/ingest").file(second).param("doc_id", "manual-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.doc_id").value("manual-1"))
                .andExpect(jsonPath("$.filename").value("manual.txt"))
                .andExpect(jsonPath("$.status").value("ready"))
                .andExpect(jsonPath("$.chunks").value(1))
                .andExpect(jsonPath("$.created").value(false));

        mockMvc.perform(get("/v1/documents/manual-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content_type").value("text/plain"))
                .andExpect(jsonPath("$.filename").value("manual.txt"));
    }

    @Test
    void queryReturnsLeanResponseWithExactSourceFields() throws Exception {
        Dtos.SearchHit hit1 = new Dtos.SearchHit(
                "doc-a#chunk-0", "doc-a", "faq.md", 0, "Warranty: 12 months.", 0.91, 0.8, 0.7
        );
        Dtos.SearchHit hit2 = new Dtos.SearchHit(
                "doc-b#chunk-1", "doc-b", "manual.txt", 1, "Extended warranty.", 0.75, 0.6, 0.5
        );
        doReturn(new Dtos.SearchResponse(List.of(hit1, hit2))).when(engineRustClient).search(any());
        when(aiPythonClient.generate(anyString(), anyList()))
                .thenReturn(new Dtos.GenerateResponse("Answer [1]", "demo-extractive", null));

        MvcResult result = mockMvc.perform(post("/v1/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Request-Id", "req-query-1")
                        .content("{\"question\":\"What is the warranty?\"}"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().string("X-Request-Id", "req-query-1"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(jsonPath("$.answer").value("Answer [1]"))
                .andExpect(jsonPath("$.model").value("demo-extractive"))
                .andExpect(jsonPath("$.mode").value("hybrid"))
                .andExpect(jsonPath("$.sources.length()").value(2))
                .andExpect(jsonPath("$.sources[0].citation_id").value(1))
                .andExpect(jsonPath("$.sources[0].doc_id").value("doc-a"))
                .andExpect(jsonPath("$.sources[0].filename").value("faq.md"))
                .andExpect(jsonPath("$.sources[0].chunk_index").value(0))
                .andExpect(jsonPath("$.sources[0].snippet").value("Warranty: 12 months."))
                .andExpect(jsonPath("$.sources[0].score").value(0.91))
                .andExpect(jsonPath("$.sources[1].citation_id").value(2))
                .andExpect(jsonPath("$.sources[1].chunk_index").value(1))
                .andReturn();

        JsonNode body = MAPPER.readTree(result.getResponse().getContentAsString());
        assertThat(fieldNames(body)).containsExactlyInAnyOrder("answer", "model", "mode", "sources");
        assertThat(fieldNames(body.path("sources").get(0)))
                .containsExactlyInAnyOrder("citation_id", "doc_id", "filename", "chunk_index", "snippet", "score");
        assertThat(body.path("sources").get(0).has("vector_score")).isFalse();
        assertThat(body.path("sources").get(0).has("bm25_score")).isFalse();
        assertThat(body.has("timings_ms")).isFalse();
        assertThat(result.getResponse().getContentAsString())
                .doesNotContain("vector_score")
                .doesNotContain("bm25_score")
                .doesNotContain("timings_ms");

        ArgumentCaptor<Dtos.SearchRequest> captor = ArgumentCaptor.forClass(Dtos.SearchRequest.class);
        verify(engineRustClient).search(captor.capture());
        assertThat(captor.getValue().queryText()).isEqualTo("What is the warranty?");
        assertThat(captor.getValue().topK()).isEqualTo(5);
        assertThat(captor.getValue().mode()).isEqualTo("hybrid");
        assertThat(captor.getValue().docIds()).isNull();
        assertThat(captor.getValue().metadataFilters()).isNull();
        assertThat(captor.getValue().vectorWeight()).isNull();
        assertThat(captor.getValue().bm25Weight()).isNull();
    }

    @Test
    void queryForwardsOptionalWeightsAndTreatsNullOrMissingAsAbsent() throws Exception {
        doReturn(new Dtos.SearchResponse(List.of())).when(engineRustClient).search(any());

        postJson("/v1/query",
                "{\"question\":\"weighted?\",\"vector_weight\":0.25,\"bm25_weight\":2.5}", 200);
        postJson("/v1/query",
                "{\"question\":\"weighted?\",\"vector_weight\":1e1,\"bm25_weight\":0}", 200);
        postJson("/v1/query",
                "{\"question\":\"weighted?\",\"vector_weight\":100,\"bm25_weight\":100}", 200);
        postJson("/v1/query", "{\"question\":\"weighted?\",\"vector_weight\":0}", 200);
        postJson("/v1/query",
                "{\"question\":\"weighted?\",\"vector_weight\":null,\"bm25_weight\":null}", 200);

        ArgumentCaptor<Dtos.SearchRequest> captor = ArgumentCaptor.forClass(Dtos.SearchRequest.class);
        verify(engineRustClient, times(5)).search(captor.capture());
        List<Dtos.SearchRequest> requests = captor.getAllValues();

        assertThat(requests.get(0).vectorWeight()).isEqualTo(0.25);
        assertThat(requests.get(0).bm25Weight()).isEqualTo(2.5);
        assertThat(requests.get(1).vectorWeight()).isEqualTo(10.0);
        assertThat(requests.get(1).bm25Weight()).isEqualTo(0.0);
        assertThat(requests.get(2).vectorWeight()).isEqualTo(100.0);
        assertThat(requests.get(2).bm25Weight()).isEqualTo(100.0);
        assertThat(requests.get(3).vectorWeight()).isEqualTo(0.0);
        assertThat(requests.get(3).bm25Weight()).isNull();
        assertThat(requests.get(4).vectorWeight()).isNull();
        assertThat(requests.get(4).bm25Weight()).isNull();

        JsonNode engineJson = MAPPER.readTree(MAPPER.writeValueAsString(requests.get(0)));
        assertThat(engineJson.path("vector_weight").asDouble()).isEqualTo(0.25);
        assertThat(engineJson.path("bm25_weight").asDouble()).isEqualTo(2.5);
        JsonNode nullJson = MAPPER.readTree(MAPPER.writeValueAsString(requests.get(4)));
        assertThat(nullJson.has("vector_weight")).isTrue();
        assertThat(nullJson.path("vector_weight").isNull()).isTrue();
        assertThat(nullJson.has("bm25_weight")).isTrue();
        assertThat(nullJson.path("bm25_weight").isNull()).isTrue();
    }

    @Test
    void queryRejectsInvalidWeightsBeforeUpstreamCalls() throws Exception {
        List<String> invalidBodies = List.of(
                "{\"question\":\"q\",\"vector_weight\":-0.1}",
                "{\"question\":\"q\",\"bm25_weight\":-1}",
                "{\"question\":\"q\",\"vector_weight\":100.01}",
                "{\"question\":\"q\",\"bm25_weight\":100.001}",
                "{\"question\":\"q\",\"vector_weight\":0,\"bm25_weight\":0}",
                "{\"question\":\"q\",\"vector_weight\":-0.0,\"bm25_weight\":0}",
                "{\"question\":\"q\",\"vector_weight\":\"1\"}",
                "{\"question\":\"q\",\"bm25_weight\":\"2\"}",
                "{\"question\":\"q\",\"vector_weight\":true}",
                "{\"question\":\"q\",\"bm25_weight\":false}",
                "{\"question\":\"q\",\"vector_weight\":[]}",
                "{\"question\":\"q\",\"bm25_weight\":{}}",
                "{\"question\":\"q\",\"vector_weight\":1e999}",
                "{\"question\":\"q\",\"bm25_weight\":-1e999}"
        );
        for (String body : invalidBodies) {
            mockMvc.perform(post("/v1/query")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("validation_error"))
                    .andExpect(jsonPath("$.detail").isString());
        }
        verifyNoInteractions(aiPythonClient, engineRustClient);
    }

    @Test
    void queryAppliesDefaultTopKClampModeAndDocIdFilter() throws Exception {
        doReturn(new Dtos.SearchResponse(List.of())).when(engineRustClient).search(any());

        postJson("/v1/query", "{\"question\":\"q\"}", 200);
        postJson("/v1/query", "{\"question\":\"q\",\"top_k\":0,\"doc_ids\":[\"doc-a\",\"doc-b\"]}", 200);
        postJson("/v1/query", "{\"question\":\"q\",\"top_k\":999,\"mode\":\"vector\"}", 200);
        postJson("/v1/query", "{\"question\":\"q\",\"mode\":\"bm25\"}", 200);

        ArgumentCaptor<Dtos.SearchRequest> captor = ArgumentCaptor.forClass(Dtos.SearchRequest.class);
        verify(engineRustClient, times(4)).search(captor.capture());
        List<Dtos.SearchRequest> requests = captor.getAllValues();
        assertThat(requests.get(0).topK()).isEqualTo(5);
        assertThat(requests.get(0).mode()).isEqualTo("hybrid");
        assertThat(requests.get(0).docIds()).isNull();

        assertThat(requests.get(1).topK()).isEqualTo(1);
        assertThat(requests.get(1).mode()).isEqualTo("hybrid");
        assertThat(requests.get(1).docIds()).containsExactly("doc-a", "doc-b");

        assertThat(requests.get(2).topK()).isEqualTo(20);
        assertThat(requests.get(2).mode()).isEqualTo("vector");
        assertThat(requests.get(2).docIds()).isNull();

        assertThat(requests.get(3).topK()).isEqualTo(5);
        assertThat(requests.get(3).mode()).isEqualTo("bm25");
        verify(aiPythonClient, times(3)).embed(anyList());
    }

    private static Map<String, String> metadataFilterAtSize(int targetBytes) {
        Map<String, String> filters = new LinkedHashMap<>();
        int base = 2 + 15 + 16 * (3 + 5);
        int last = targetBytes - base - 15 * 247;
        for (int i = 0; i < 15; i++) {
            filters.put(String.format("k%02d", i), "a".repeat(247));
        }
        filters.put("k15", "a".repeat(last));
        return filters;
    }

    @Test
    void queryWithMetadataFiltersForwardsToEngineAndRejectsInvalidFilters() throws Exception {
        doReturn(new Dtos.SearchResponse(List.of())).when(engineRustClient).search(any());

        postJson("/v1/query",
                "{\"question\":\"filtered?\",\"metadata_filters\":{\"source\":\"faq\",\"tier\":\"gold\"}}", 200);
        postJson("/v1/query", "{\"question\":\"filtered?\",\"metadata_filters\":null}", 200);
        postJson("/v1/query", "{\"question\":\"filtered?\",\"metadata_filters\":{}}", 200);

        Map<String, String> boundary = metadataFilterAtSize(4096);
        String boundaryBody = MAPPER.writeValueAsString(Map.of("question", "boundary?", "metadata_filters", boundary));
        assertThat(MAPPER.writeValueAsString(boundary)).hasSize(4096);
        postJson("/v1/query", boundaryBody, 200);

        ArgumentCaptor<Dtos.SearchRequest> captor = ArgumentCaptor.forClass(Dtos.SearchRequest.class);
        verify(engineRustClient, times(4)).search(captor.capture());
        List<Dtos.SearchRequest> requests = captor.getAllValues();

        assertThat(requests.get(0).metadataFilters())
                .containsEntry("source", "faq")
                .containsEntry("tier", "gold");
        assertThat(requests.get(1).metadataFilters()).isNull();
        assertThat(requests.get(2).metadataFilters()).isNull();
        assertThat(requests.get(3).metadataFilters()).hasSize(16).containsEntry("k15", "a".repeat(246));

        JsonNode engineJson = MAPPER.readTree(MAPPER.writeValueAsString(requests.get(0)));
        assertThat(engineJson.has("metadata_filters")).isTrue();
        assertThat(engineJson.path("metadata_filters").path("source").asText()).isEqualTo("faq");
        assertThat(engineJson.path("metadata_filters").path("tier").asText()).isEqualTo("gold");
        JsonNode nullFilterJson = MAPPER.readTree(MAPPER.writeValueAsString(requests.get(1)));
        assertThat(nullFilterJson.has("metadata_filters")).isTrue();
        assertThat(nullFilterJson.path("metadata_filters").isNull()).isTrue();

        List<String> invalidBodies = new ArrayList<>(List.of(
                "{\"question\":\"q\",\"metadata_filters\":[]}",
                "{\"question\":\"q\",\"metadata_filters\":\"x\"}",
                "{\"question\":\"q\",\"metadata_filters\":1}",
                "{\"question\":\"q\",\"metadata_filters\":true}",
                "{\"question\":\"q\",\"metadata_filters\":{\"k\":1}}",
                "{\"question\":\"q\",\"metadata_filters\":{\"k\":null}}",
                "{\"question\":\"q\",\"metadata_filters\":{\"k\":true}}",
                "{\"question\":\"q\",\"metadata_filters\":{\"k\":[]}}",
                "{\"question\":\"q\",\"metadata_filters\":{\"k\":{}}}",
                "{\"question\":\"q\",\"metadata_filters\":{\"bad key\":\"v\"}}",
                "{\"question\":\"q\",\"metadata_filters\":{\"k\":\"" + "a".repeat(257) + "\"}}",
                "{\"question\":\"q\",\"metadata_filters\":{\"k\":\"a\\u0001b\"}}"
        ));
        StringBuilder tooMany = new StringBuilder("{\"question\":\"q\",\"metadata_filters\":{");
        for (int i = 0; i < 33; i++) {
            if (i > 0) {
                tooMany.append(',');
            }
            tooMany.append("\"k").append(i).append("\":\"v\"");
        }
        tooMany.append("}}");
        invalidBodies.add(tooMany.toString());
        Map<String, String> overBoundary = metadataFilterAtSize(4097);
        assertThat(MAPPER.writeValueAsString(overBoundary)).hasSize(4097);
        invalidBodies.add(MAPPER.writeValueAsString(Map.of("question", "q", "metadata_filters", overBoundary)));

        for (String body : invalidBodies) {
            mockMvc.perform(post("/v1/query")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("validation_error"));
        }
        verify(engineRustClient, times(4)).search(any());
        verify(aiPythonClient, times(4)).embed(anyList());
    }

    @Test
    void legacyApiQueryShapeRemainsUnchangedAndIgnoresAdvancedFieldsByDefault() throws Exception {
        doReturn(new Dtos.SearchResponse(List.of())).when(engineRustClient).search(any());

        MvcResult result = mockMvc.perform(post("/api/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"legacy warranty?\",\"top_k\":3,\"mode\":\"hybrid\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode body = MAPPER.readTree(result.getResponse().getContentAsString());
        assertThat(fieldNames(body)).contains("answer", "model", "mode", "sources");

        ArgumentCaptor<Dtos.SearchRequest> captor = ArgumentCaptor.forClass(Dtos.SearchRequest.class);
        verify(engineRustClient).search(captor.capture());
        Dtos.SearchRequest search = captor.getValue();
        assertThat(search.queryText()).isEqualTo("legacy warranty?");
        assertThat(search.topK()).isEqualTo(3);
        assertThat(search.mode()).isEqualTo("hybrid");
        assertThat(search.metadataFilters()).isNull();

        JsonNode engineJson = MAPPER.readTree(MAPPER.writeValueAsString(search));
        assertThat(engineJson.has("metadata_filters")).isTrue();
        assertThat(engineJson.path("metadata_filters").isNull()).isTrue();
        assertThat(engineJson.has("vector_weight")).isTrue();
        assertThat(engineJson.path("vector_weight").isNull()).isTrue();
        assertThat(engineJson.has("bm25_weight")).isTrue();
        assertThat(engineJson.path("bm25_weight").isNull()).isTrue();
        assertThat(engineJson.has("rerank")).isTrue();
        assertThat(engineJson.path("rerank").isNull()).isTrue();
        assertThat(engineJson.has("rerank_lambda")).isTrue();
        assertThat(engineJson.path("rerank_lambda").isNull()).isTrue();
        assertThat(search.rerank()).isNull();
        assertThat(search.rerankLambda()).isNull();
    }

    @Test
    void legacyApiQueryIgnoresAdvancedFieldsAndKeepsDefaults() throws Exception {
        doReturn(new Dtos.SearchResponse(List.of())).when(engineRustClient).search(any());

        mockMvc.perform(post("/api/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"legacy advanced?\",\"top_k\":3,\"mode\":\"hybrid\","
                                + "\"metadata_filters\":{\"source\":\"faq\"},"
                                + "\"vector_weight\":0.25,\"bm25_weight\":2.5,"
                                + "\"rerank\":\"mmr\",\"rerank_lambda\":0.4}"))
                .andExpect(status().isOk());

        ArgumentCaptor<Dtos.SearchRequest> captor = ArgumentCaptor.forClass(Dtos.SearchRequest.class);
        verify(engineRustClient).search(captor.capture());
        Dtos.SearchRequest search = captor.getValue();
        assertThat(search.queryText()).isEqualTo("legacy advanced?");
        assertThat(search.topK()).isEqualTo(3);
        assertThat(search.metadataFilters()).isNull();
        assertThat(search.vectorWeight()).isNull();
        assertThat(search.bm25Weight()).isNull();
        assertThat(search.rerank()).isNull();
        assertThat(search.rerankLambda()).isNull();

        JsonNode engineJson = MAPPER.readTree(MAPPER.writeValueAsString(search));
        assertThat(engineJson.path("metadata_filters").isNull()).isTrue();
        assertThat(engineJson.path("vector_weight").isNull()).isTrue();
        assertThat(engineJson.path("bm25_weight").isNull()).isTrue();
        assertThat(engineJson.path("rerank").isNull()).isTrue();
        assertThat(engineJson.path("rerank_lambda").isNull()).isTrue();
    }

    @Test
    void legacyApiQueryRejectsMalformedAdvancedFieldTypesWith400MalformedBody() throws Exception {
        List<String> malformedBodies = List.of(
                "{\"question\":\"q\",\"metadata_filters\":[]}",
                "{\"question\":\"q\",\"metadata_filters\":\"not-an-object\"}",
                "{\"question\":\"q\",\"metadata_filters\":{\"k\":[]}}",
                "{\"question\":\"q\",\"vector_weight\":\"heavy\"}",
                "{\"question\":\"q\",\"vector_weight\":[]}",
                "{\"question\":\"q\",\"bm25_weight\":{}}",
                "{\"question\":\"q\",\"rerank\":[]}",
                "{\"question\":\"q\",\"rerank\":{}}",
                "{\"question\":\"q\",\"rerank_lambda\":\"abc\"}",
                "{\"question\":\"q\",\"rerank_lambda\":[]}"
        );
        for (String body : malformedBodies) {
            mockMvc.perform(post("/api/query")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("validation_error"))
                    .andExpect(jsonPath("$.detail").value("Malformed request body."));
        }
        verifyNoInteractions(aiPythonClient, engineRustClient);
    }

    @Test
    void queryDefaultsRerankToOffAndForwardsNullToEngine() throws Exception {
        doReturn(new Dtos.SearchResponse(List.of())).when(engineRustClient).search(any());

        postJson("/v1/query", "{\"question\":\"default?\"}", 200);
        postJson("/v1/query", "{\"question\":\"none?\",\"rerank\":\"none\"}", 200);
        postJson("/v1/query",
                "{\"question\":\"null?\",\"rerank\":null,\"rerank_lambda\":null}", 200);

        ArgumentCaptor<Dtos.SearchRequest> captor = ArgumentCaptor.forClass(Dtos.SearchRequest.class);
        verify(engineRustClient, times(3)).search(captor.capture());
        for (Dtos.SearchRequest request : captor.getAllValues()) {
            assertThat(request.rerank()).isNull();
            assertThat(request.rerankLambda()).isNull();
        }
        JsonNode engineJson = MAPPER.readTree(MAPPER.writeValueAsString(captor.getAllValues().get(0)));
        assertThat(engineJson.has("rerank")).isTrue();
        assertThat(engineJson.path("rerank").isNull()).isTrue();
        assertThat(engineJson.has("rerank_lambda")).isTrue();
        assertThat(engineJson.path("rerank_lambda").isNull()).isTrue();
    }

    @Test
    void queryForwardsMmrRerankWithDefaultAndExplicitLambda() throws Exception {
        doReturn(new Dtos.SearchResponse(List.of())).when(engineRustClient).search(any());

        postJson("/v1/query", "{\"question\":\"mmr?\",\"rerank\":\"mmr\"}", 200);
        postJson("/v1/query",
                "{\"question\":\"mmr?\",\"mode\":\"vector\",\"rerank\":\"mmr\",\"rerank_lambda\":0}", 200);
        postJson("/v1/query",
                "{\"question\":\"mmr?\",\"mode\":\"hybrid\",\"rerank\":\"mmr\",\"rerank_lambda\":1}", 200);

        ArgumentCaptor<Dtos.SearchRequest> captor = ArgumentCaptor.forClass(Dtos.SearchRequest.class);
        verify(engineRustClient, times(3)).search(captor.capture());
        List<Dtos.SearchRequest> requests = captor.getAllValues();
        assertThat(requests.get(0).rerank()).isEqualTo("mmr");
        assertThat(requests.get(0).rerankLambda()).isEqualTo(0.7);
        assertThat(requests.get(1).mode()).isEqualTo("vector");
        assertThat(requests.get(1).rerank()).isEqualTo("mmr");
        assertThat(requests.get(1).rerankLambda()).isEqualTo(0.0);
        assertThat(requests.get(2).rerank()).isEqualTo("mmr");
        assertThat(requests.get(2).rerankLambda()).isEqualTo(1.0);

        JsonNode engineJson = MAPPER.readTree(MAPPER.writeValueAsString(requests.get(0)));
        assertThat(engineJson.path("rerank").asText()).isEqualTo("mmr");
        assertThat(engineJson.path("rerank_lambda").asDouble()).isEqualTo(0.7);
    }

    @Test
    void queryRejectsInvalidRerankOptionsBeforeUpstreamCalls() throws Exception {
        List<String> invalidBodies = List.of(
                "{\"question\":\"q\",\"rerank\":5}",
                "{\"question\":\"q\",\"rerank\":true}",
                "{\"question\":\"q\",\"rerank\":[]}",
                "{\"question\":\"q\",\"rerank\":{}}",
                "{\"question\":\"q\",\"rerank\":\"bogus\"}",
                "{\"question\":\"q\",\"rerank\":\"\"}",
                "{\"question\":\"q\",\"rerank_lambda\":0.5}",
                "{\"question\":\"q\",\"rerank\":\"none\",\"rerank_lambda\":0.7}",
                "{\"question\":\"q\",\"rerank\":null,\"rerank_lambda\":0.5}",
                "{\"question\":\"q\",\"mode\":\"bm25\",\"rerank\":\"mmr\"}",
                "{\"question\":\"q\",\"mode\":\"bm25\",\"rerank\":\"mmr\",\"rerank_lambda\":0.5}",
                "{\"question\":\"q\",\"mode\":\"vector\",\"rerank\":\"mmr\",\"rerank_lambda\":\"0.5\"}",
                "{\"question\":\"q\",\"mode\":\"vector\",\"rerank\":\"mmr\",\"rerank_lambda\":true}",
                "{\"question\":\"q\",\"mode\":\"vector\",\"rerank\":\"mmr\",\"rerank_lambda\":[]}",
                "{\"question\":\"q\",\"mode\":\"vector\",\"rerank\":\"mmr\",\"rerank_lambda\":{}}",
                "{\"question\":\"q\",\"mode\":\"vector\",\"rerank\":\"mmr\",\"rerank_lambda\":-0.1}",
                "{\"question\":\"q\",\"mode\":\"vector\",\"rerank\":\"mmr\",\"rerank_lambda\":1.1}",
                "{\"question\":\"q\",\"mode\":\"vector\",\"rerank\":\"mmr\",\"rerank_lambda\":1e999}"
        );
        for (String body : invalidBodies) {
            mockMvc.perform(post("/v1/query")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("validation_error"))
                    .andExpect(jsonPath("$.detail").isString());
        }

        MvcResult lambdaWithoutMmr = mockMvc.perform(post("/v1/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"q\",\"rerank_lambda\":0.5}"))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertThat(MAPPER.readTree(lambdaWithoutMmr.getResponse().getContentAsString())
                .path("detail").asText())
                .isEqualTo("rerank_lambda requires rerank=mmr");

        MvcResult bm25Mmr = mockMvc.perform(post("/v1/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"q\",\"mode\":\"bm25\",\"rerank\":\"mmr\"}"))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertThat(MAPPER.readTree(bm25Mmr.getResponse().getContentAsString())
                .path("detail").asText())
                .isEqualTo("rerank=mmr requires vector or hybrid mode");

        verifyNoInteractions(aiPythonClient, engineRustClient);
    }

    @Test
    void queryWithZeroHitsReturnsFallbackWithEmptySourcesAndNullModel() throws Exception {
        doReturn(new Dtos.SearchResponse(List.of())).when(engineRustClient).search(any());

        MvcResult result = mockMvc.perform(post("/v1/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"question without answer\"}"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.mode").value("hybrid"))
                .andExpect(jsonPath("$.sources").isArray())
                .andExpect(jsonPath("$.sources.length()").value(0))
                .andReturn();

        JsonNode body = MAPPER.readTree(result.getResponse().getContentAsString());
        assertThat(fieldNames(body)).containsExactlyInAnyOrder("answer", "model", "mode", "sources");
        assertThat(body.path("answer").asText()).isNotBlank();
        assertThat(body.has("model")).isTrue();
        assertThat(body.path("model").isNull()).isTrue();
        verify(aiPythonClient, never()).generate(anyString(), anyList());
    }

    @Test
    void documentsListGetDeleteAndNotFoundSemanticsPreserveLegacyApi() throws Exception {
        documentRepository.insertProcessing("default", "failed-1", "bad.md", "text/markdown", 10L);
        documentRepository.markFailed("default", "failed-1", "raw secret SQL SELECT * FROM documents http://internal:8002");

        MvcResult listResult = mockMvc.perform(get("/v1/documents"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].doc_id").value("failed-1"))
                .andExpect(jsonPath("$[0].status").value("failed"))
                .andExpect(jsonPath("$[0].error_message").doesNotExist())
                .andReturn();
        assertThat(listResult.getResponse().getContentAsString())
                .doesNotContain("secret")
                .doesNotContain("SQL")
                .doesNotContain("internal:8002")
                .doesNotContain("error_message");

        MvcResult detailResult = mockMvc.perform(get("/v1/documents/failed-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("failed"))
                .andExpect(jsonPath("$.filename").value("bad.md"))
                .andExpect(jsonPath("$.error_message").doesNotExist())
                .andReturn();
        assertThat(detailResult.getResponse().getContentAsString())
                .doesNotContain("secret")
                .doesNotContain("SQL")
                .doesNotContain("internal:8002");

        mockMvc.perform(get("/v1/documents/missing-1").header("X-Request-Id", "req-404"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string("X-Request-Id", "req-404"))
                .andExpect(jsonPath("$.code").value("not_found"))
                .andExpect(jsonPath("$.request_id").value("req-404"))
                .andExpect(jsonPath("$.instance").value("/v1/documents/missing-1"))
                .andExpect(jsonPath("$.detail").isString());

        mockMvc.perform(delete("/v1/documents/missing-1").header("X-Request-Id", "req-del-404"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string("X-Request-Id", "req-del-404"))
                .andExpect(jsonPath("$.code").value("not_found"))
                .andExpect(jsonPath("$.request_id").value("req-del-404"));
        verify(engineRustClient, never()).deleteDocument("default", "missing-1");

        JsonNode created = postJson(
                "/v1/ingest",
                "{\"text\":\"to delete\",\"doc_id\":\"doc-del\"}",
                201
        );
        assertThat(created.path("doc_id").asText()).isEqualTo("doc-del");

        mockMvc.perform(delete("/v1/documents/doc-del").header("X-Request-Id", "req-del-ok"))
                .andExpect(status().isNoContent())
                .andExpect(header().string("X-Request-Id", "req-del-ok"))
                .andExpect(content().string(""));
        verify(engineRustClient).deleteDocument("default", "doc-del");

        mockMvc.perform(get("/v1/documents/doc-del"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"));
        mockMvc.perform(delete("/v1/documents/doc-del"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"));

        mockMvc.perform(get("/api/documents"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].doc_id").value("failed-1"))
                .andExpect(jsonPath("$[0].status").value("FAILED"))
                .andExpect(jsonPath("$[0].error_message").isString());

        mockMvc.perform(delete("/api/documents/never-existed"))
                .andExpect(status().isNoContent());
    }

    @Test
    void ingestConcurrencyBusyReturns503WithRetryAfterAndFailureReleasesPermit() throws Exception {
        assertThat(ingestConcurrencyGuard.tryAcquire()).isTrue();
        try {
            mockMvc.perform(post("/v1/ingest")
                            .contentType(MediaType.APPLICATION_JSON)
                            .header("X-Request-Id", "req-busy")
                            .content("{\"text\":\"busy\"}"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(header().string("Retry-After", "1"))
                    .andExpect(header().string("X-Request-Id", "req-busy"))
                    .andExpect(jsonPath("$.code").value("service_unavailable"))
                    .andExpect(jsonPath("$.status").value(503))
                    .andExpect(jsonPath("$.request_id").value("req-busy"))
                    .andExpect(jsonPath("$.detail").isString());
        } finally {
            ingestConcurrencyGuard.release();
        }
        verifyNoInteractions(aiPythonClient, engineRustClient);

        doThrow(new UpstreamServiceException(500, "ai-python", "raw secret http://internal:8001 stack trace"))
                .when(aiPythonClient).parse(anyString(), any(byte[].class));
        mockMvc.perform(post("/v1/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"failure\"}"))
                .andExpect(status().isBadGateway())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("upstream_unavailable"))
                .andExpect(content().string(org.hamcrest.Matchers.not(
                        org.hamcrest.Matchers.containsString("raw secret"))));

        MvcResult legacyFailedDocs = mockMvc.perform(get("/api/documents"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].status").value("FAILED"))
                .andExpect(jsonPath("$[0].error_message").value("Upstream service returned an error."))
                .andReturn();
        assertThat(legacyFailedDocs.getResponse().getContentAsString())
                .doesNotContain("raw secret")
                .doesNotContain("internal:8001")
                .doesNotContain("stack trace");

        stubSuccessfulParse();
        mockMvc.perform(post("/v1/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Request-Id", "req-after-fail")
                        .content("{\"text\":\"after the failure\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().string("X-Request-Id", "req-after-fail"))
                .andExpect(jsonPath("$.status").value("ready"));
    }

    @Test
    void v1UpstreamErrorsAreSanitizedAndReplaceFailurePreservesReadyDocument() throws Exception {
        JsonNode created = postJson(
                "/v1/ingest",
                "{\"text\":\"Warranty: 12 months.\",\"filename\":\"old.md\",\"doc_id\":\"faq\"}",
                201
        );
        assertThat(created.path("filename").asText()).isEqualTo("old.md");

        doThrow(new UpstreamServiceException(
                402, "ai-python", "Your balance is empty; key sk-secret at http://internal:8001"
        )).when(aiPythonClient).embed(anyList());

        MvcResult failed = mockMvc.perform(post("/v1/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Request-Id", "req-replace-fail")
                        .content("{\"text\":\"new content\",\"filename\":\"new.md\",\"doc_id\":\"faq\"}"))
                .andExpect(status().isBadGateway())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string("X-Request-Id", "req-replace-fail"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.type").value("https://ragv2.local/problems/upstream-unavailable"))
                .andExpect(jsonPath("$.title").value("Bad Gateway"))
                .andExpect(jsonPath("$.status").value(502))
                .andExpect(jsonPath("$.detail").value("Upstream service returned an error."))
                .andExpect(jsonPath("$.code").value("upstream_unavailable"))
                .andExpect(jsonPath("$.request_id").value("req-replace-fail"))
                .andExpect(jsonPath("$.instance").value("/v1/ingest"))
                .andExpect(jsonPath("$.service").doesNotExist())
                .andReturn();
        assertThat(failed.getResponse().getContentAsString())
                .doesNotContain("balance")
                .doesNotContain("sk-secret")
                .doesNotContain("internal:8001")
                .doesNotContain("http://")
                .doesNotContain("ai-python");

        mockMvc.perform(get("/v1/documents/faq"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.filename").value("old.md"))
                .andExpect(jsonPath("$.status").value("ready"))
                .andExpect(jsonPath("$.chunk_count").value(1));

        doThrow(new UpstreamServiceException(
                429, "ai-python", "provider rate limit raw details"
        )).when(aiPythonClient).embed(anyList());
        MvcResult rateLimited = mockMvc.perform(post("/v1/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"what is the warranty?\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(jsonPath("$.code").value("service_unavailable"))
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.service").doesNotExist())
                .andReturn();
        assertThat(rateLimited.getResponse().getContentAsString())
                .doesNotContain("provider rate limit")
                .doesNotContain("ai-python");
    }

    @Test
    void timeoutPropertiesAreRegisteredAndBoundFromConfiguration() {
        assertThat(timeoutProperties).isNotNull();
        assertThat(timeoutProperties.aiPythonMs()).isEqualTo(120000);
        assertThat(timeoutProperties.engineRustMs()).isEqualTo(60000);
        assertThat(timeoutProperties.healthProbeMs()).isEqualTo(2000);
        assertThat(timeoutProperties.streamTimeoutMs()).isEqualTo(180000);
    }
}
