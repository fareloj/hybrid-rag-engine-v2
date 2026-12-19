package com.ragv2.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.model.UpstreamServiceException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:v1_security_foundation_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local"
})
class V1SecurityFoundationTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private Environment environment;

    @MockitoBean
    private AiPythonClient aiPythonClient;

    @MockitoBean
    private EngineRustClient engineRustClient;

    private void stubHealthyUpstreams() {
        when(aiPythonClient.health()).thenReturn(Map.of(
                "status", "ok",
                "api_key_configured", false,
                "mode", "demo",
                "chat_url", "http://internal-ai:8001",
                "text_model", "secret-model"
        ));
        when(engineRustClient.health()).thenReturn(Map.of(
                "status", "ok",
                "document_count", 2,
                "chunk_count", 5,
                "embedding_dim", 384,
                "error", "raw rust error"
        ));
    }

    @Test
    void healthEndpointsAndStaticUiArePublicAndSanitized() throws Exception {
        stubHealthyUpstreams();

        mockMvc.perform(get("/healthz"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"))
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(header().exists("X-Request-Id"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));

        MvcResult health = mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(jsonPath("$.status").value("ok"))
                .andExpect(jsonPath("$.gateway.documents_in_db").isNumber())
                .andExpect(jsonPath("$.ai_python.status").value("ok"))
                .andExpect(jsonPath("$.ai_python.mode").value("demo"))
                .andExpect(jsonPath("$.ai_python.chat_url").doesNotExist())
                .andExpect(jsonPath("$.ai_python.text_model").doesNotExist())
                .andExpect(jsonPath("$.engine_rust.status").value("ok"))
                .andExpect(jsonPath("$.engine_rust.document_count").value(2))
                .andExpect(jsonPath("$.engine_rust.chunk_count").value(5))
                .andExpect(jsonPath("$.engine_rust.embedding_dim").value(384))
                .andExpect(jsonPath("$.engine_rust.error").doesNotExist())
                .andReturn();
        assertThat(health.getResponse().getContentAsString())
                .doesNotContain("internal-ai")
                .doesNotContain("secret-model")
                .doesNotContain("raw rust error");

        mockMvc.perform(get("/")).andExpect(status().isOk());
        mockMvc.perform(get("/app.js")).andExpect(status().isOk());
        mockMvc.perform(get("/styles.css")).andExpect(status().isOk());
    }

    @Test
    void localProtectedEndpointWorksWithoutKeyAndEchoesRequestId() throws Exception {
        mockMvc.perform(get("/api/documents").header("X-Request-Id", "req-local-1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray())
                .andExpect(header().string("X-Request-Id", "req-local-1"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));

        MvcResult invalidId = mockMvc.perform(get("/api/documents").header("X-Request-Id", "bad id!"))
                .andExpect(status().isOk())
                .andReturn();
        String generated = invalidId.getResponse().getHeader("X-Request-Id");
        assertThat(generated).matches("[0-9a-fA-F-]{36}");
    }

    @Test
    void localGuardRejectsForbiddenHostAndOriginAndAllowsDockerHosts() throws Exception {
        stubHealthyUpstreams();

        mockMvc.perform(get("/api/health").header("Host", "evil.example").header("X-Request-Id", "req-host"))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("forbidden_host"))
                .andExpect(jsonPath("$.request_id").value("req-host"))
                .andExpect(header().string("X-Request-Id", "req-host"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"));

        mockMvc.perform(get("/api/health")
                        .header("Host", "localhost:8080")
                        .header("Origin", "http://evil.example"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("forbidden_origin"));

        mockMvc.perform(get("/api/health")
                        .header("Host", "localhost:8080")
                        .header("Origin", "http://localhost:8080"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/health").header("Host", "gateway-java:8080"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/health").header("Host", "host.docker.internal:8080"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/health").header("Host", "[::1]:8080"))
                .andExpect(status().isOk());

        mockMvc.perform(options("/api/query")
                        .header("Host", "localhost:8080")
                        .header("Origin", "http://localhost:8080")
                        .header("Access-Control-Request-Method", "POST"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Methods"));
    }

    @Test
    void legacyApiErrorsUseProblemDetailsWhilePreservingDetailAndService() throws Exception {
        mockMvc.perform(post("/api/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Request-Id", "req-legacy-err")
                        .content("{\"question\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Question must not be empty."))
                .andExpect(jsonPath("$.code").value("validation_error"))
                .andExpect(jsonPath("$.request_id").value("req-legacy-err"))
                .andExpect(jsonPath("$.instance").value("/api/query"));

        when(aiPythonClient.embed(anyList()))
                .thenThrow(new UpstreamServiceException(402, "ai-python", "Your balance is empty"));
        mockMvc.perform(post("/api/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"what is the warranty?\"}"))
                .andExpect(status().isPaymentRequired())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.service").value("ai-python"))
                .andExpect(jsonPath("$.detail").value("Your balance is empty"))
                .andExpect(jsonPath("$.status").value(402))
                .andExpect(jsonPath("$.code").isString())
                .andExpect(jsonPath("$.request_id").isString());
    }

    @Test
    void unknownRoutesAndWrongMethodsReturnProblemDetails() throws Exception {
        mockMvc.perform(get("/v1/does-not-exist").header("X-Request-Id", "req-404"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("not_found"))
                .andExpect(jsonPath("$.request_id").value("req-404"))
                .andExpect(jsonPath("$.instance").value("/v1/does-not-exist"));

        mockMvc.perform(get("/api/does-not-exist"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("not_found"))
                .andExpect(jsonPath("$.detail").isString());

        mockMvc.perform(post("/api/health"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("method_not_allowed"));
    }

    @Test
    void jsonBodyOverDefaultLimitReturns413ProblemBeforeReachingController() throws Exception {
        String huge = "{\"question\":\"" + "a".repeat(66000) + "\"}";
        mockMvc.perform(post("/api/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Request-Id", "req-big-body")
                        .content(huge.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string("X-Request-Id", "req-big-body"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value("payload_too_large"))
                .andExpect(jsonPath("$.request_id").value("req-big-body"))
                .andExpect(jsonPath("$.status").value(413));

        mockMvc.perform(post("/api/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{not-json"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("validation_error"));
    }

    @Test
    void serverErrorConfigurationPreventsLeakingDetails() {
        assertThat(environment.getProperty("server.error.include-message")).isEqualTo("never");
        assertThat(environment.getProperty("server.error.include-stacktrace")).isEqualTo("never");
        assertThat(environment.getProperty("server.error.include-binding-errors")).isEqualTo("never");
        assertThat(environment.getProperty("server.error.include-exception")).isEqualTo("false");
    }
}
