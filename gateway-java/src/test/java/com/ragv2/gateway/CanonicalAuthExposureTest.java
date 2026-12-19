package com.ragv2.gateway;

import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.model.Dtos;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;

/**
 * C2 regression: encoded/matrix-parameter spellings of protected paths must
 * be classified by their canonical (Spring MVC) path for auth, RBAC,
 * rate limiting, JSON body limits and OpenAI error-envelope detection,
 * while genuinely public paths stay public. Uses a real servlet container
 * and sends request targets exactly as written.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:canonical_auth_exposure_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=public",
        "rag.security.auth-mode=auto",
        "rag.security.api-key=admin-key-0123456789abcdef0123456789",
        "rag.api-keys.json=[{\"name\":\"reader\",\"key\":\"reader-key-0123456789abcdef0123456\",\"tenant\":\"tenant-a\",\"roles\":[\"read\"]}]",
        "rag.metrics.token=test-metrics-token-123",
        "rag.limits.rate-limit-query-per-minute=1",
        "rag.limits.rate-limit-ingest-per-minute=10000",
        "rag.limits.rate-limit-auth-failures-per-minute=10000",
        "rag.limits.max-ingest-json-bytes=128"
})
class CanonicalAuthExposureTest {
    private static final String ADMIN_KEY = "admin-key-0123456789abcdef0123456789";
    private static final String READ_KEY = "reader-key-0123456789abcdef0123456";

    @LocalServerPort
    private int port;

    @MockitoBean
    private AiPythonClient aiPythonClient;

    @MockitoBean
    private EngineRustClient engineRustClient;

    private HttpResponse<String> raw(String method, String path, String apiKey, String jsonBody)
            throws Exception {
        HttpRequestBuilderHolder builder = new HttpRequestBuilderHolder(method, path);
        return builder.send(apiKey, jsonBody);
    }

    private final class HttpRequestBuilderHolder {
        private final String method;
        private final String path;

        HttpRequestBuilderHolder(String method, String path) {
            this.method = method;
            this.path = path;
        }

        HttpResponse<String> send(String apiKey, String jsonBody) throws Exception {
            java.net.http.HttpRequest.Builder builder = java.net.http.HttpRequest.newBuilder(
                    URI.create("http://localhost:" + port + path));
            if (apiKey != null) {
                builder.header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey);
            }
            if (jsonBody != null) {
                builder.header(HttpHeaders.CONTENT_TYPE, "application/json");
                builder.method(method, java.net.http.HttpRequest.BodyPublishers.ofString(jsonBody));
            } else {
                builder.method(method, java.net.http.HttpRequest.BodyPublishers.noBody());
            }
            return HttpClient.newHttpClient().send(
                    builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        }
    }

    private void stubQueryFlow() {
        when(aiPythonClient.health()).thenReturn(Map.of("status", "ok"));
        when(engineRustClient.health()).thenReturn(Map.of("status", "ok"));
        when(aiPythonClient.embed(anyList())).thenReturn(
                new Dtos.EmbedResponse(List.of(List.of(1.0, 0.0)), "embed-model", 2));
        when(engineRustClient.search(any())).thenReturn(new Dtos.SearchResponse(List.of(
                new Dtos.SearchHit("doc-1#chunk-0", "doc-1", "notes.md", 0, "hello", 1.0, 0.5, 0.5))));
        when(aiPythonClient.generate(any(), anyList())).thenReturn(
                new Dtos.GenerateResponse("the answer", "text-model", null));
    }

    @Test
    void encodedAndMatrixProtectedPathsRequireAuthentication() throws Exception {
        for (String path : new String[]{
                "/%76%31/documents",
                "/v1;/documents",
                "/v1/documents;foo=1",
                "/%61pi/documents",
                "/v1/%64ocuments",
                "/v1%3bfoo/documents",
                "/%76%31%3bfoo/documents",
        }) {
            HttpResponse<String> response = raw("GET", path, null, null);
            assertThat(response.statusCode()).as("path=%s must require auth", path)
                    .isEqualTo(HttpStatus.UNAUTHORIZED.value());
            assertThat(response.body()).as("path=%s", path).contains("\"unauthorized\"");
        }
    }

    @Test
    void encodedProtectedPathsWithAdminKeySucceed() throws Exception {
        for (String path : new String[]{"/%76%31/documents", "/v1;/documents", "/%61pi/documents"}) {
            HttpResponse<String> response = raw("GET", path, ADMIN_KEY, null);
            assertThat(response.statusCode()).as("path=%s with admin key", path)
                    .isEqualTo(HttpStatus.OK.value());
        }
    }

    @Test
    void encodedQueryWithInsufficientRoleIsForbiddenAndOpenAiEnvelopeApplies() throws Exception {
        stubQueryFlow();
        // Read-only key lacks the query permission on the canonical path.
        HttpResponse<String> forbidden = raw("POST", "/%76%31/query", READ_KEY,
                "{\"question\":\"hello\"}");
        assertThat(forbidden.statusCode()).isEqualTo(HttpStatus.FORBIDDEN.value());
        assertThat(forbidden.body()).contains("\"forbidden\"");

        // Unauthenticated encoded OpenAI path keeps the OpenAI error envelope.
        HttpResponse<String> openAi = raw("POST", "/%76%31/chat/completions", null,
                "{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        assertThat(openAi.statusCode()).isEqualTo(HttpStatus.UNAUTHORIZED.value());
        assertThat(openAi.body())
                .contains("\"error\"")
                .contains("\"invalid_request_error\"")
                .contains("\"code\":\"unauthorized\"");
    }

    @Test
    void encodedQueryIsRateLimitedInQueryBucket() throws Exception {
        stubQueryFlow();
        HttpResponse<String> first = raw("POST", "/%76%31/query", ADMIN_KEY,
                "{\"question\":\"hello\"}");
        assertThat(first.statusCode()).as(first.body()).isEqualTo(HttpStatus.OK.value());

        HttpResponse<String> second = raw("POST", "/v1;/query", ADMIN_KEY,
                "{\"question\":\"hello again\"}");
        assertThat(second.statusCode()).as(second.body())
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS.value());
        assertThat(second.headers().firstValue(HttpHeaders.RETRY_AFTER)).isPresent();
    }

    @Test
    void encodedIngestPathUsesIngestJsonBodyLimit() throws Exception {
        String oversized = "{\"text\":\"" + "x".repeat(200)
                + "\",\"filename\":\"notes.md\",\"doc_id\":\"big-doc\"}";
        HttpResponse<String> response = raw("POST", "/%76%31/ingest", ADMIN_KEY, oversized);
        assertThat(response.statusCode()).as(response.body())
                .isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE.value());
        assertThat(response.body()).contains("\"payload_too_large\"");
    }

    @Test
    void canonicalPublicPathsStayPublic() throws Exception {
        stubQueryFlow();
        HttpResponse<String> health = raw("GET", "/%76%31/health", null, null);
        assertThat(health.statusCode()).as(health.body()).isEqualTo(HttpStatus.OK.value());

        HttpResponse<String> legacyHealth = raw("GET", "/api/health", null, null);
        assertThat(legacyHealth.statusCode()).isEqualTo(HttpStatus.OK.value());

        HttpResponse<String> openapi = raw("GET", "/v1/openapi.yaml", null, null);
        assertThat(openapi.statusCode()).isEqualTo(HttpStatus.OK.value());
        assertThat(openapi.body()).contains("openapi");

        HttpResponse<String> ui = raw("GET", "/", null, null);
        assertThat(ui.statusCode()).isEqualTo(HttpStatus.OK.value());
        assertThat(ui.body()).contains("Hybrid RAG Engine v2");
    }
}
