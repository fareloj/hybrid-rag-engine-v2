package com.ragv2.gateway;

import com.ragv2.gateway.service.GatewayMetrics;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
// Observability must be ON here: without it Boot's test customizer disables
// metrics export itself, and this test would pass for the wrong reason.
// With export on, the 404 can only come from rag.metrics.enabled=false
// being coupled to the Actuator endpoint (see application.yml).
@AutoConfigureObservability(metrics = true)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:metrics_disabled_exposure_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local",
        "rag.metrics.enabled=false"
})
class MetricsDisabledExposureTest {
    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private Environment environment;

    @Autowired
    private GatewayMetrics gatewayMetrics;

    @Test
    void disabledMetricsReturn404EvenWithObservabilityEnabled() throws Exception {
        assertThat(environment.getProperty("management.endpoint.prometheus.enabled", Boolean.class))
                .isFalse();
        gatewayMetrics.recordJobOutcome("failed");
        MvcResult result = mockMvc.perform(get("/metrics"))
                .andExpect(status().isNotFound())
                .andReturn();
        assertThat(result.getResponse().getContentAsString())
                .doesNotContain("rag_ingest_jobs_total")
                .doesNotContain("rag_ingest_jobs_queued");
    }

    @Test
    void uiRootStillWorksWhenMetricsDisabled() throws Exception {
        mockMvc.perform(get("/"))
                .andExpect(status().isOk());
    }
}
