package com.ragv2.gateway;

import com.ragv2.gateway.controller.HealthController;
import com.ragv2.gateway.service.ReadinessService;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ReadinessEndpointTest {

    @Test
    void readyReturns200WithSanitizedBody() throws Exception {
        ReadinessService readiness = mock(ReadinessService.class);
        when(readiness.readiness()).thenReturn(new ReadinessService.ReadinessResult("ready", List.of()));
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new HealthController(readiness)).build();

        mockMvc.perform(get("/readyz"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ready"))
                .andExpect(jsonPath("$.reasons").doesNotExist());
    }

    @Test
    void notReadyReturns503WithReasons() throws Exception {
        ReadinessService readiness = mock(ReadinessService.class);
        when(readiness.readiness()).thenReturn(new ReadinessService.ReadinessResult(
                "not_ready", List.of("embedding_provider_config_missing", "generation_provider_config_missing")));
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new HealthController(readiness)).build();

        mockMvc.perform(get("/readyz"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("not_ready"))
                .andExpect(jsonPath("$.reasons[0]").value("embedding_provider_config_missing"))
                .andExpect(jsonPath("$.reasons[1]").value("generation_provider_config_missing"));
    }
}
