package com.ragv2.gateway;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:metrics_disabled_exposure_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local",
        "rag.metrics.enabled=false"
})
class MetricsDisabledExposureTest {
    @Autowired
    private MockMvc mockMvc;

    @Test
    void disabledMetricsReturn404() throws Exception {
        mockMvc.perform(get("/metrics"))
                .andExpect(status().isNotFound());
    }

    @Test
    void uiRootStillWorksWhenMetricsDisabled() throws Exception {
        mockMvc.perform(get("/"))
                .andExpect(status().isOk());
    }
}
