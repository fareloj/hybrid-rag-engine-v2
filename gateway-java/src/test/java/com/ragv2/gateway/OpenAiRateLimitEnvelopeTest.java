package com.ragv2.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.model.Dtos;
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
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:openai_rate_limit_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local",
        "rag.api-keys.json=[{\"name\":\"limiter\",\"key\":\"limiter-key-0123456789abcdef0123456789abcdef\",\"tenant\":\"default\",\"roles\":[\"query\"]}]",
        "rag.limits.rate-limit-query-per-minute=2",
        "rag.limits.rate-limit-ingest-per-minute=10000",
        "rag.limits.rate-limit-auth-failures-per-minute=10000",
        "rag.cors.allowed-origins=http://localhost:3000"
})
class OpenAiRateLimitEnvelopeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String LIMITER = "limiter-key-0123456789abcdef0123456789abcdef";
    private static final String ORIGIN = "http://localhost:3000";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AiPythonClient aiPythonClient;

    @MockitoBean
    private EngineRustClient engineRustClient;

    @Test
    void rateLimitOnEmbeddingsUsesOpenAiEnvelopeWithRetryAfterAndCorsHeaders() throws Exception {
        when(aiPythonClient.embed(anyList())).thenReturn(new Dtos.EmbedResponse(
                List.of(List.of(0.5, 0.5)), "embed-model", 2, Map.of("prompt_tokens", 1, "total_tokens", 1)));
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post("/v1/embeddings")
                            .header("Host", "localhost")
                            .header("Origin", ORIGIN)
                            .header("Authorization", "Bearer " + LIMITER)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"input\":\"hello\"}"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Access-Control-Allow-Origin", ORIGIN));
        }

        MvcResult limited = mockMvc.perform(post("/v1/embeddings")
                        .header("Host", "localhost")
                        .header("Origin", ORIGIN)
                        .header("Authorization", "Bearer " + LIMITER)
                        .header("X-Request-Id", "req-openai-429")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"input\":\"hello\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(header().string("Access-Control-Allow-Origin", ORIGIN))
                .andExpect(header().string("X-Request-Id", "req-openai-429"))
                .andReturn();
        assertThat(limited.getResponse().getContentType()).startsWith(MediaType.APPLICATION_JSON_VALUE);
        assertThat(limited.getResponse().getContentType()).doesNotContain("problem+json");
        JsonNode root = MAPPER.readTree(limited.getResponse().getContentAsString());
        assertThat(root.fieldNames()).toIterable().containsExactly("error");
        JsonNode error = root.path("error");
        assertThat(error.path("message").asText()).isEqualTo("Rate limit exceeded. Try again later.");
        assertThat(error.path("type").asText()).isEqualTo("rate_limit_error");
        assertThat(error.path("param").isNull()).isTrue();
        assertThat(error.path("code").asText()).isEqualTo("rate_limited");
    }
}
