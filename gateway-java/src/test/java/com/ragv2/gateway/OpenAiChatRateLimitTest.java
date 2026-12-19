package com.ragv2.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:openai_chat_rate_limit_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local",
        "rag.api-keys.json=[{\"name\":\"querier\",\"key\":\"query-key-0123456789abcdef0123456789abcdef\",\"tenant\":\"default\",\"roles\":[\"query\"]}]",
        "rag.limits.rate-limit-query-per-minute=1",
        "rag.limits.rate-limit-ingest-per-minute=10000",
        "rag.limits.rate-limit-auth-failures-per-minute=10000"
})
class OpenAiChatRateLimitTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String QUERY = "query-key-0123456789abcdef0123456789abcdef";
    private static final String BODY =
            "{\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}],\"stream\":true}";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private RagOrchestrator orchestrator;

    @MockitoBean
    private AiPythonClient aiPythonClient;

    @MockitoBean
    private EngineRustClient engineRustClient;

    @Test
    void chatStreamingUsesQueryRateLimitBucketAndOpenAiEnvelope() throws Exception {
        when(orchestrator.retrieve(anyString(), any())).thenReturn(
                new RagOrchestrator.RetrievalResult(
                        "hello", "hybrid", List.of(), List.of(), 1L, 1L));

        MvcResult asyncResult = mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(request().asyncStarted())
                .andReturn();
        mockMvc.perform(asyncDispatch(asyncResult))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM));

        MvcResult limited = mockMvc.perform(post("/v1/chat/completions")
                        .header("Authorization", "Bearer " + QUERY)
                        .header("X-Request-Id", "req-chat-429")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(BODY))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(header().string("X-Request-Id", "req-chat-429"))
                .andReturn();
        assertThat(limited.getResponse().getContentType()).startsWith(MediaType.APPLICATION_JSON_VALUE);
        JsonNode root = MAPPER.readTree(limited.getResponse().getContentAsString());
        assertThat(root.path("error").path("message").asText())
                .isEqualTo("Rate limit exceeded. Try again later.");
        assertThat(root.path("error").path("type").asText()).isEqualTo("rate_limit_error");
        assertThat(root.path("error").path("code").asText()).isEqualTo("rate_limited");
        assertThat(root.path("error").path("param").isNull()).isTrue();
    }
}
