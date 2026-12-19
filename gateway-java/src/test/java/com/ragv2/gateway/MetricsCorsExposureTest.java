package com.ragv2.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CORS (registered at +5) wraps the metrics token filter (+26): its headers
 * must be present on metrics 401/200 responses for allowed origins.
 */
@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability(metrics = true)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:metrics_cors_exposure_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local",
        "rag.metrics.token=test-metrics-token-123",
        "rag.cors.allowed-origins=http://localhost:3000"
})
class MetricsCorsExposureTest {
    private static final String ORIGIN = "http://localhost:3000";

    @Autowired
    private MockMvc mockMvc;

    @Test
    void metrics401And200CarryCorsHeadersForAllowedOrigin() throws Exception {
        mockMvc.perform(get("/metrics").header("Origin", ORIGIN))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("Access-Control-Allow-Origin", ORIGIN))
                .andExpect(header().string("WWW-Authenticate",
                        org.hamcrest.Matchers.containsString("ragv2-metrics")));

        var ok = mockMvc.perform(get("/metrics")
                        .header("Origin", ORIGIN)
                        .header("Authorization", "Bearer test-metrics-token-123"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", ORIGIN))
                .andReturn();
        assertThat(ok.getResponse().getContentAsString()).contains("rag_ingest_jobs_queued");
    }

    @Test
    void metricsPreflightIsAnsweredByCorsBeforeTokenFilter() throws Exception {
        mockMvc.perform(options("/metrics")
                        .header("Origin", ORIGIN)
                        .header("Access-Control-Request-Method", "GET"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Allow-Origin", ORIGIN));
    }
}
