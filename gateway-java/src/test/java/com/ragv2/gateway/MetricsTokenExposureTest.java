package com.ragv2.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@AutoConfigureObservability(metrics = true)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:metrics_token_exposure_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local",
        "rag.metrics.token=test-metrics-token-123"
})
class MetricsTokenExposureTest {
    @Autowired
    private MockMvc mockMvc;

    @org.springframework.boot.test.web.server.LocalServerPort
    private int port;

    private java.net.http.HttpResponse<String> rawGet(String path, String authorization) throws Exception {
        java.net.http.HttpRequest.Builder builder = java.net.http.HttpRequest.newBuilder(
                java.net.URI.create("http://localhost:" + port + path));
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        return java.net.http.HttpClient.newHttpClient().send(
                builder.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void metricsRequiresBearerToken() throws Exception {
        MvcResult unauthorized = mockMvc.perform(get("/metrics"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate",
                        org.hamcrest.Matchers.containsString("ragv2-metrics")))
                .andReturn();
        assertThat(unauthorized.getResponse().getContentAsString())
                .contains("unauthorized")
                .doesNotContain("test-metrics-token-123");

        mockMvc.perform(get("/metrics").header("Authorization", "Bearer wrong-token-value-000"))
                .andExpect(status().isUnauthorized());

        MvcResult ok = mockMvc.perform(get("/metrics")
                        .header("Authorization", "Bearer test-metrics-token-123"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(ok.getResponse().getContentAsString()).contains("rag_ingest_jobs_queued");
    }

    @Test
    void canonicalMetricsVariantsRequireTokenOverRealHttp() throws Exception {
        String[] variants = {
                "/metrics;foo=1",
                "/metrics;a=b",
                "/%6detrics",
                "/%6Detrics",
        };
        for (String variant : variants) {
            java.net.http.HttpResponse<String> rejected = rawGet(variant, null);
            assertThat(rejected.statusCode()).as("variant=%s no token", variant).isEqualTo(401);
            assertThat(rejected.body())
                    .as("variant=%s", variant)
                    .contains("\"unauthorized\"")
                    .contains("Authentication required.")
                    .doesNotContain("test-metrics-token-123");
            assertThat(rejected.headers().firstValue("WWW-Authenticate").orElse(""))
                    .as("variant=%s", variant)
                    .contains("ragv2-metrics");

            java.net.http.HttpResponse<String> wrong = rawGet(variant, "Bearer wrong-token-value-000");
            assertThat(wrong.statusCode()).as("variant=%s wrong token", variant).isEqualTo(401);

            java.net.http.HttpResponse<String> accepted =
                    rawGet(variant, "Bearer test-metrics-token-123");
            assertThat(accepted.statusCode())
                    .as("variant=%s valid token body=%s", variant, accepted.body()).isEqualTo(200);
            assertThat(accepted.body()).as("variant=%s", variant).contains("rag_ingest_jobs_queued");
        }

        // Encoded-semicolon variant: Tomcat keeps %3b encoded in the servlet
        // path, so Spring MVC lookup never matches the Actuator handler and
        // a *valid* token reaches routing (404 there), while a missing/wrong
        // token is still rejected 401 by the filter (fail-closed, no bypass).
        java.net.http.HttpResponse<String> encodedSemiRejected = rawGet("/metrics%3bfoo=1", null);
        assertThat(encodedSemiRejected.statusCode()).isEqualTo(401);
        assertThat(encodedSemiRejected.body()).contains("\"unauthorized\"");
        java.net.http.HttpResponse<String> encodedSemiWrong =
                rawGet("/metrics%3bfoo=1", "Bearer wrong-token-value-000");
        assertThat(encodedSemiWrong.statusCode()).isEqualTo(401);
        java.net.http.HttpResponse<String> encodedSemiAccepted =
                rawGet("/metrics%3bfoo=1", "Bearer test-metrics-token-123");
        assertThat(encodedSemiAccepted.statusCode())
                .as("valid token must pass the filter (routing may 404): %s", encodedSemiAccepted.body())
                .isNotEqualTo(401);
        assertThat(encodedSemiAccepted.body()).doesNotContain("Authentication required.");
    }

    @Test
    void uiRootIsNotProtectedByMetricsToken() throws Exception {
        mockMvc.perform(get("/"))
                .andExpect(status().isOk());
    }
}
