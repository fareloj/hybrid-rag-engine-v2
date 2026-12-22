package com.ragv2.gateway;

import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:api_key_auth_integration_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=public",
        "rag.metrics.token=test-metrics-token-123",
        "rag.security.auth-mode=auto",
        "rag.security.api-key=current-key-0123456789abcdef0123456789",
        "rag.security.api-key-previous=previous-key-0123456789abcdef01234567"
})
class ApiKeyAuthIntegrationTest {
    private static final String CURRENT_KEY = "current-key-0123456789abcdef0123456789";
    private static final String PREVIOUS_KEY = "previous-key-0123456789abcdef01234567";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AiPythonClient aiPythonClient;

    @MockitoBean
    private EngineRustClient engineRustClient;

    private void stubHealthyUpstreams() {
        when(aiPythonClient.health()).thenReturn(Map.of(
                "status", "ok",
                "api_key_configured", false,
                "llm_api_key_configured", false,
                "embedding_api_key_configured", false,
                "mode", "demo",
                "embedding_mode", "demo",
                "generation_mode", "demo"));
        when(engineRustClient.health()).thenReturn(Map.of("status", "ok", "document_count", 0, "chunk_count", 0));
    }

    @Test
    void healthAndUiRemainPublicWithoutKeyInPublicMode() throws Exception {
        stubHealthyUpstreams();
        mockMvc.perform(get("/healthz"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"));
        mockMvc.perform(get("/readyz"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ready"));
        mockMvc.perform(get("/api/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"));
        mockMvc.perform(get("/v1/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"));
        mockMvc.perform(get("/v1/openapi.yaml"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/yaml"));
        mockMvc.perform(get("/")).andExpect(status().isOk());
    }

    @Test
    void protectedEndpointsRequireKeyAndFollowExposureMatrix() throws Exception {
        mockMvc.perform(get("/api/documents").header("X-Request-Id", "req-401"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string("WWW-Authenticate", "Bearer realm=\"ragv2\""))
                .andExpect(header().string("X-Request-Id", "req-401"))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.code").value("unauthorized"))
                .andExpect(jsonPath("$.detail").value("Authentication required."))
                .andExpect(jsonPath("$.request_id").value("req-401"))
                .andExpect(jsonPath("$.instance").value("/api/documents"));

        mockMvc.perform(get("/api/documents").header("Authorization", "Bearer " + CURRENT_KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray());
        mockMvc.perform(get("/api/documents").header("X-API-Key", CURRENT_KEY))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/documents").header("Authorization", "Bearer " + PREVIOUS_KEY))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/documents").header("Authorization", "Bearer wrong-key-0123456789abcdef0123456789"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", "Bearer realm=\"ragv2\""))
                .andExpect(jsonPath("$.detail").value("Authentication required."));

        mockMvc.perform(post("/v1/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"hi\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthorized"));

        mockMvc.perform(get("/v1/openapi.yaml"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/yaml"));
    }

    @Test
    void bearerWinsAndQueryStringKeyIsIgnored() throws Exception {
        mockMvc.perform(get("/api/documents")
                        .header("Authorization", "Bearer wrong-key-0123456789abcdef0123456789")
                        .header("X-API-Key", CURRENT_KEY))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(get("/api/documents")
                        .header("Authorization", "Bearer " + CURRENT_KEY)
                        .header("X-API-Key", "wrong-key"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/documents?api_key=" + CURRENT_KEY))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void publicModeDoesNotApplyLocalHostGuardButHasNoCorsHeaders() throws Exception {
        mockMvc.perform(get("/api/documents")
                        .header("Host", "evil.example")
                        .header("Origin", "http://evil.example")
                        .header("Authorization", "Bearer " + CURRENT_KEY))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));

        mockMvc.perform(get("/api/documents")
                        .header("Host", "evil.example")
                        .header("Origin", "http://evil.example"))
                .andExpect(status().isUnauthorized());
    }
}
