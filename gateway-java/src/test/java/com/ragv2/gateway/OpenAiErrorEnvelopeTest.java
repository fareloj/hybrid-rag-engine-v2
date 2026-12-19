package com.ragv2.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.model.UpstreamServiceException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:openai_error_envelope_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local",
        "rag.api-keys.json=["
                + "{\"name\":\"admin\",\"key\":\"admin-key-0123456789abcdef0123456789abcdef\",\"tenant\":\"default\",\"roles\":[\"admin\"]},"
                + "{\"name\":\"read\",\"key\":\"read-key-0123456789abcdef0123456789abcdef\",\"tenant\":\"default\",\"roles\":[\"read\"]},"
                + "{\"name\":\"query\",\"key\":\"query-key-0123456789abcdef0123456789abcdef\",\"tenant\":\"default\",\"roles\":[\"query\"]}"
                + "]",
        "rag.limits.max-json-bytes=512",
        "rag.limits.rate-limit-query-per-minute=10000",
        "rag.limits.rate-limit-ingest-per-minute=10000",
        "rag.limits.rate-limit-auth-failures-per-minute=10000",
        "rag.cors.allowed-origins=http://localhost:3000"
})
class OpenAiErrorEnvelopeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ADMIN = "admin-key-0123456789abcdef0123456789abcdef";
    private static final String READ = "read-key-0123456789abcdef0123456789abcdef";
    private static final String QUERY = "query-key-0123456789abcdef0123456789abcdef";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AiPythonClient aiPythonClient;

    @MockitoBean
    private EngineRustClient engineRustClient;

    private static JsonNode body(MvcResult result) throws Exception {
        return MAPPER.readTree(result.getResponse().getContentAsString());
    }

    private static void assertOpenAiEnvelope(
            MvcResult result,
            int status,
            String type,
            String code,
            String message
    ) throws Exception {
        assertThat(result.getResponse().getStatus()).isEqualTo(status);
        assertThat(result.getResponse().getContentType())
                .startsWith(MediaType.APPLICATION_JSON_VALUE);
        assertThat(result.getResponse().getContentType())
                .doesNotContain("problem+json");
        JsonNode root = body(result);
        assertThat(root.fieldNames()).toIterable().containsExactly("error");
        JsonNode error = root.path("error");
        assertThat(error.fieldNames()).toIterable().containsExactly("message", "type", "param", "code");
        assertThat(error.path("message").asText()).isEqualTo(message);
        assertThat(error.path("type").asText()).isEqualTo(type);
        assertThat(error.has("param")).isTrue();
        assertThat(error.path("param").isNull()).isTrue();
        assertThat(error.path("code").asText()).isEqualTo(code);
    }

    @Test
    void validationErrorsUseOpenAiEnvelopeOnOpenAiPaths() throws Exception {
        MvcResult result = mockMvc.perform(post("/v1/embeddings")
                        .header("Authorization", "Bearer " + QUERY)
                        .header("X-Request-Id", "req-openai-validation")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(header().string("X-Request-Id", "req-openai-validation"))
                .andReturn();
        assertOpenAiEnvelope(
                result, 400, "invalid_request_error", "validation_error",
                "Field 'input' must be a non-empty string or array of non-empty strings.");

        MvcResult chatResult = mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"messages\":[{\"role\":\"user\",\"content\":\"q\"}],\"tools\":[]}"))
                .andReturn();
        assertOpenAiEnvelope(
                chatResult, 400, "invalid_request_error", "validation_error",
                "Field 'tools' is not supported.");
    }

    @Test
    void authFailuresUseOpenAiEnvelopeAndKeepCorsHeadersWhenConfigured() throws Exception {
        MvcResult missingKey = mockMvc.perform(get("/v1/models")
                        .header("Host", "localhost")
                        .header("Origin", "http://localhost:3000")
                        .header("X-Request-Id", "req-openai-401"))
                .andExpect(header().string("X-Request-Id", "req-openai-401"))
                .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:3000"))
                .andReturn();
        assertOpenAiEnvelope(missingKey, 401, "invalid_request_error", "unauthorized",
                "Authentication required.");

        MvcResult invalidKey = mockMvc.perform(get("/v1/models")
                        .header("Authorization", "Bearer wrong-key"))
                .andReturn();
        assertOpenAiEnvelope(invalidKey, 401, "invalid_request_error", "unauthorized",
                "Authentication required.");
    }

    @Test
    void permissionErrorsUseOpenAiEnvelopeForReadOnlyKeyOnEmbeddingsAndChat() throws Exception {
        for (String path : new String[]{"/v1/embeddings", "/v1/chat/completions"}) {
            MvcResult result = mockMvc.perform(post(path)
                            .header("Authorization", "Bearer " + READ)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"input\":\"x\"}"))
                    .andReturn();
            assertOpenAiEnvelope(result, 403, "invalid_request_error", "forbidden",
                    "API key lacks required permission 'query'.");
        }
    }

    @Test
    void unknownModelsSubpathUsesOpenAiEnvelopeWhileOtherUnknownPathsKeepProblemDetails() throws Exception {
        MvcResult modelsSubpath = mockMvc.perform(get("/v1/models/foo")
                        .header("Authorization", "Bearer " + READ))
                .andReturn();
        assertOpenAiEnvelope(modelsSubpath, 404, "invalid_request_error", "not_found",
                "Resource not found.");

        MvcResult unknownAdmin = mockMvc.perform(get("/v1/unknown")
                        .header("Authorization", "Bearer " + ADMIN))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andReturn();
        JsonNode problem = body(unknownAdmin);
        assertThat(problem.path("code").asText()).isEqualTo("not_found");
        assertThat(problem.has("type")).isTrue();
        assertThat(problem.has("error")).isFalse();

        MvcResult unknownRead = mockMvc.perform(get("/v1/unknown")
                        .header("Authorization", "Bearer " + READ))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andReturn();
        assertThat(body(unknownRead).path("code").asText()).isEqualTo("forbidden");
    }

    @Test
    void filterErrorsUseOpenAiEnvelopeForPayloadTooLargeAndCorsRejection() throws Exception {
        StringBuilder huge = new StringBuilder("{\"input\":\"");
        huge.append("x".repeat(600)).append("\"}");
        MvcResult tooLarge = mockMvc.perform(post("/v1/embeddings")
                        .header("Host", "localhost")
                        .header("Origin", "http://localhost:3000")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(huge.toString()))
                .andExpect(header().string("Access-Control-Allow-Origin", "http://localhost:3000"))
                .andReturn();
        assertOpenAiEnvelope(tooLarge, 413, "invalid_request_error", "payload_too_large",
                "Request body exceeds the maximum allowed size.");

        MvcResult corsRejected = mockMvc.perform(post("/v1/embeddings")
                        .header("Host", "localhost")
                        .header("Origin", "https://evil.example")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"input\":\"x\"}"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"))
                .andReturn();
        assertOpenAiEnvelope(corsRejected, 403, "invalid_request_error", "forbidden_origin",
                "Origin is not allowed.");
    }

    @Test
    void queryValidationAndUpstreamErrorsKeepProblemDetailsShape() throws Exception {
        MvcResult queryError = mockMvc.perform(post("/v1/query")
                        .header("Authorization", "Bearer " + ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andReturn();
        JsonNode problem = body(queryError);
        assertThat(problem.path("code").asText()).isEqualTo("validation_error");
        assertThat(problem.path("detail").asText()).isEqualTo("Question must not be empty.");
        assertThat(problem.has("type")).isTrue();
        assertThat(problem.has("request_id")).isTrue();
        assertThat(problem.has("error")).isFalse();
    }

    @Test
    void internalAndUpstreamErrorsUseServerErrorTypeOnOpenAiPaths() throws Exception {
        when(aiPythonClient.embed(anyList())).thenThrow(new RuntimeException("secret internal detail"));
        MvcResult internal = mockMvc.perform(post("/v1/embeddings")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"input\":\"x\"}"))
                .andReturn();
        assertOpenAiEnvelope(internal, 500, "server_error", "internal_error",
                "An unexpected error occurred.");
        assertThat(internal.getResponse().getContentAsString()).doesNotContain("secret");

        org.mockito.Mockito.doThrow(new UpstreamServiceException(502, "ai-python", "raw provider detail"))
                .when(aiPythonClient).embed(anyList());
        MvcResult upstream = mockMvc.perform(post("/v1/embeddings")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"input\":\"x\"}"))
                .andReturn();
        assertOpenAiEnvelope(upstream, 502, "server_error", "upstream_unavailable",
                "Upstream service returned an error.");
        assertThat(upstream.getResponse().getContentAsString()).doesNotContain("raw provider detail");
    }
}
