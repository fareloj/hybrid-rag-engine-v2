package com.ragv2.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.config.CorsProperties;
import com.ragv2.gateway.model.Dtos;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:cors_filter_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local",
        "rag.api-keys.json=["
                + "{\"name\":\"admin\",\"key\":\"admin-key-0123456789abcdef0123456789abcdef\",\"tenant\":\"default\",\"roles\":[\"admin\"]},"
                + "{\"name\":\"reader\",\"key\":\"read-key-0123456789abcdef0123456789abcdef\",\"tenant\":\"default\",\"roles\":[\"read\"]},"
                + "{\"name\":\"limiter\",\"key\":\"limit-key-0123456789abcdef0123456789abcdef\",\"tenant\":\"default\",\"roles\":[\"admin\"]}"
                + "]",
        "rag.limits.max-json-bytes=512",
        "rag.limits.rate-limit-query-per-minute=2",
        "rag.limits.rate-limit-ingest-per-minute=10000",
        "rag.limits.rate-limit-auth-failures-per-minute=10000",
        "rag.cors.allowed-origins=http://localhost:3000,https://app.example"
})
class CorsFilterIntegrationTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ADMIN = "admin-key-0123456789abcdef0123456789abcdef";
    private static final String READER = "read-key-0123456789abcdef0123456789abcdef";
    private static final String LIMITER = "limit-key-0123456789abcdef0123456789abcdef";
    private static final String ALLOWED_ORIGIN = "http://localhost:3000";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private CorsProperties corsProperties;

    @MockitoBean
    private AiPythonClient aiPythonClient;

    @MockitoBean
    private EngineRustClient engineRustClient;

    @BeforeEach
    void setUp() {
        when(engineRustClient.search(any())).thenReturn(new Dtos.SearchResponse(List.of()));
        when(aiPythonClient.health()).thenReturn(java.util.Map.of("status", "ok"));
        when(engineRustClient.health()).thenReturn(java.util.Map.of("status", "ok"));
    }

    @Test
    void ymlDefaultMaxAgeAppliesWhenPropertyNotOverridden() {
        assertThat(corsProperties.maxAgeSeconds()).isEqualTo(600L);
        assertThat(corsProperties.allowedOriginSet()).containsExactly(ALLOWED_ORIGIN, "https://app.example");
    }

    @Test
    void preflightFromAllowedOriginSucceedsWithoutAuthOrInnerFilters() throws Exception {
        mockMvc.perform(options("/v1/query")
                        .header("Origin", ALLOWED_ORIGIN)
                        .header("Access-Control-Request-Method", "POST")
                        .header("Access-Control-Request-Headers",
                                "Authorization, X-API-Key, Content-Type, Idempotency-Key, X-Request-Id"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", ALLOWED_ORIGIN))
                .andExpect(header().string("Access-Control-Allow-Methods", "GET,POST,DELETE,OPTIONS"))
                .andExpect(header().string("Access-Control-Allow-Headers",
                        "Authorization, X-API-Key, Content-Type, Idempotency-Key, X-Request-Id"))
                .andExpect(header().string("Access-Control-Expose-Headers",
                        "X-Request-Id, Retry-After, Idempotent-Replayed, Location, X-Total-Count, Link"))
                .andExpect(header().string("Access-Control-Max-Age", "600"))
                .andExpect(header().doesNotExist("Access-Control-Allow-Credentials"));
    }

    @Test
    void actualRequestWithAllowedOriginCarriesCorsHeadersAndPassesLocalGuard() throws Exception {
        MvcResult result = mockMvc.perform(get("/v1/documents")
                        .header("Host", "localhost")
                        .header("Origin", "https://app.example")
                        .header("Authorization", "Bearer " + ADMIN))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", "https://app.example"))
                .andExpect(header().string("Access-Control-Expose-Headers",
                        "X-Request-Id, Retry-After, Idempotent-Replayed, Location, X-Total-Count, Link"))
                .andReturn();
        assertThat(result.getResponse().getContentType()).startsWith(MediaType.APPLICATION_JSON_VALUE);
    }

    @Test
    void filterErrorsIncludeCorsHeadersForAllowedOrigin() throws Exception {
        // 401 AuthFilter (missing key)
        mockMvc.perform(get("/v1/documents")
                        .header("Host", "localhost")
                        .header("Origin", ALLOWED_ORIGIN))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Access-Control-Allow-Origin", ALLOWED_ORIGIN));

        // 403 RBAC policy (read key cannot query)
        mockMvc.perform(post("/v1/query")
                        .header("Host", "localhost")
                        .header("Origin", ALLOWED_ORIGIN)
                        .header("Authorization", "Bearer " + READER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"hello\",\"mode\":\"bm25\"}"))
                .andExpect(status().isForbidden())
                .andExpect(header().string("Access-Control-Allow-Origin", ALLOWED_ORIGIN));

        // 403 LocalExposureGuardFilter (evil Host)
        mockMvc.perform(get("/v1/documents")
                        .header("Host", "evil.example")
                        .header("Origin", ALLOWED_ORIGIN)
                        .header("Authorization", "Bearer " + ADMIN))
                .andExpect(status().isForbidden())
                .andExpect(header().string("Access-Control-Allow-Origin", ALLOWED_ORIGIN));

        // 413 JsonBodyLimitFilter (oversize JSON body)
        String bigBody = "{\"question\":\"" + "x".repeat(600) + "\",\"mode\":\"bm25\"}";
        mockMvc.perform(post("/v1/query")
                        .header("Host", "localhost")
                        .header("Origin", ALLOWED_ORIGIN)
                        .header("Authorization", "Bearer " + ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(bigBody))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(header().string("Access-Control-Allow-Origin", ALLOWED_ORIGIN));
    }

    @Test
    void rateLimitErrorIncludesCorsHeadersAndRetryAfterForAllowedOrigin() throws Exception {
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post("/v1/query")
                            .header("Host", "localhost")
                            .header("Origin", ALLOWED_ORIGIN)
                            .header("Authorization", "Bearer " + LIMITER)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"question\":\"hello\",\"mode\":\"bm25\"}"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Access-Control-Allow-Origin", ALLOWED_ORIGIN));
        }
        mockMvc.perform(post("/v1/query")
                        .header("Host", "localhost")
                        .header("Origin", ALLOWED_ORIGIN)
                        .header("Authorization", "Bearer " + LIMITER)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"hello\",\"mode\":\"bm25\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(header().string("Access-Control-Allow-Origin", ALLOWED_ORIGIN));
    }

    @Test
    void disallowedOriginIsRejectedWithProblemDetailsAndNoCorsHeaders() throws Exception {
        MvcResult preflight = mockMvc.perform(options("/v1/query")
                        .header("Origin", "https://evil.example")
                        .header("Access-Control-Request-Method", "POST"))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"))
                .andReturn();
        assertThat(preflight.getResponse().getContentType()).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        JsonNode preflightJson = MAPPER.readTree(preflight.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(preflightJson.path("code").asText()).isEqualTo("forbidden_origin");
        assertThat(preflightJson.path("detail").asText()).isEqualTo("Origin is not allowed.");
        assertThat(preflightJson.path("status").asInt()).isEqualTo(403);
        assertThat(preflight.getResponse().getContentAsString()).doesNotContain("Invalid CORS request");

        // Disallowed preflight method/header are also rejected with the same ProblemDetails.
        for (String[] invalidPreflight : new String[][]{
                {ALLOWED_ORIGIN, "PUT", "Content-Type"},
                {ALLOWED_ORIGIN, "POST", "X-Evil-Header"},
                {"https://evil.example", "POST", "Content-Type"}
        }) {
            MvcResult rejected = mockMvc.perform(options("/v1/query")
                            .header("Origin", invalidPreflight[0])
                            .header("Access-Control-Request-Method", invalidPreflight[1])
                            .header("Access-Control-Request-Headers", invalidPreflight[2]))
                    .andExpect(status().isForbidden())
                    .andExpect(header().doesNotExist("Access-Control-Allow-Origin"))
                    .andReturn();
            assertThat(rejected.getResponse().getContentType())
                    .startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            JsonNode rejectedJson = MAPPER.readTree(
                    rejected.getResponse().getContentAsString(StandardCharsets.UTF_8));
            assertThat(rejectedJson.path("code").asText()).isEqualTo("forbidden_origin");
            assertThat(rejectedJson.path("detail").asText()).isEqualTo("Origin is not allowed.");
        }

        MvcResult actual = mockMvc.perform(post("/v1/query")
                        .header("Host", "localhost")
                        .header("Origin", "https://evil.example")
                        .header("Authorization", "Bearer " + ADMIN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"hello\",\"mode\":\"bm25\"}"))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"))
                .andReturn();
        assertThat(actual.getResponse().getContentType()).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        JsonNode actualJson = MAPPER.readTree(actual.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(actualJson.path("code").asText()).isEqualTo("forbidden_origin");
        assertThat(actualJson.path("detail").asText()).isEqualTo("Origin is not allowed.");
        assertThat(actual.getResponse().getContentAsString()).doesNotContain("Invalid CORS request");

        // Missing Origin on an actual cross-origin-looking request is not CORS; inner filters still run.
        mockMvc.perform(get("/v1/documents")
                        .header("Host", "evil.example")
                        .header("Authorization", "Bearer " + ADMIN))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist("Access-Control-Allow-Origin"));
    }

    @Test
    void evilHostStillRejectedEvenWhenOriginIsAllowlisted() throws Exception {
        MvcResult result = mockMvc.perform(get("/v1/documents")
                        .header("Host", "evil.example")
                        .header("Origin", ALLOWED_ORIGIN)
                        .header("Authorization", "Bearer " + ADMIN))
                .andExpect(status().isForbidden())
                .andReturn();
        JsonNode json = MAPPER.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(json.path("code").asText()).isEqualTo("forbidden_host");
        assertThat(json.path("detail").asText()).isEqualTo("Host is not allowed.");
    }
}
