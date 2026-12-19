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

@SpringBootTest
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
    void uiRootIsNotProtectedByMetricsToken() throws Exception {
        mockMvc.perform(get("/"))
                .andExpect(status().isOk());
    }
}
