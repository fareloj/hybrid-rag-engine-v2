package com.ragv2.gateway;

import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.service.RagOrchestrator;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:v1_query_stream_rate_limit_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local",
        "rag.api-keys.json=["
                + "{\"name\":\"reader\",\"key\":\"read-key-0123456789abcdef0123456789abcdef\",\"tenant\":\"default\",\"roles\":[\"read\"]},"
                + "{\"name\":\"querier\",\"key\":\"query-key-0123456789abcdef0123456789abcdef\",\"tenant\":\"default\",\"roles\":[\"query\"]}"
                + "]",
        "rag.limits.rate-limit-query-per-minute=1",
        "rag.limits.rate-limit-ingest-per-minute=10000",
        "rag.limits.rate-limit-auth-failures-per-minute=10000"
})
class V1QueryStreamRateLimitTest {
    private static final String READ = "read-key-0123456789abcdef0123456789abcdef";
    private static final String QUERY = "query-key-0123456789abcdef0123456789abcdef";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private RagOrchestrator orchestrator;

    @MockitoBean
    private AiPythonClient aiPythonClient;

    @MockitoBean
    private EngineRustClient engineRustClient;

    @Test
    void streamingQueryUsesQueryPermissionAndQueryRateLimitBucket() throws Exception {
        when(orchestrator.retrieve(anyString(), any())).thenReturn(new RagOrchestrator.RetrievalResult(
                "q", "bm25", List.of(), List.of(), 0L, 1L));

        mockMvc.perform(post("/v1/query")
                        .header("Authorization", "Bearer " + READ)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"q\",\"stream\":true}"))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("forbidden"))
                .andExpect(jsonPath("$.detail").value("API key lacks required permission 'query'."));

        MvcResult asyncResult = mockMvc.perform(post("/v1/query")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"q\",\"stream\":true}"))
                .andExpect(request().asyncStarted())
                .andReturn();
        mockMvc.perform(asyncDispatch(asyncResult))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(header().string("X-Accel-Buffering", "no"));

        mockMvc.perform(post("/v1/query")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"q\",\"stream\":true}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("rate_limited"));
    }
}
