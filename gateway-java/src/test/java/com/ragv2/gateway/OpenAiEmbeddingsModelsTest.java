package com.ragv2.gateway;

import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.model.Dtos;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:openai_embeddings_models_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local",
        "rag.api-keys.json=["
                + "{\"name\":\"admin\",\"key\":\"admin-key-0123456789abcdef0123456789abcdef\",\"tenant\":\"default\",\"roles\":[\"admin\"]},"
                + "{\"name\":\"read\",\"key\":\"read-key-0123456789abcdef0123456789abcdef\",\"tenant\":\"default\",\"roles\":[\"read\"]},"
                + "{\"name\":\"query\",\"key\":\"query-key-0123456789abcdef0123456789abcdef\",\"tenant\":\"default\",\"roles\":[\"query\"]}"
                + "]",
        "rag.limits.rate-limit-query-per-minute=10000",
        "rag.limits.rate-limit-ingest-per-minute=10000",
        "rag.limits.rate-limit-auth-failures-per-minute=10000"
})
class OpenAiEmbeddingsModelsTest {
    private static final String READ = "read-key-0123456789abcdef0123456789abcdef";
    private static final String QUERY = "query-key-0123456789abcdef0123456789abcdef";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AiPythonClient aiPythonClient;

    @MockitoBean
    private EngineRustClient engineRustClient;

    @Test
    void embeddingsStringInputReturnsOpenAiShapeWithUsageAndResolvedModel() throws Exception {
        when(aiPythonClient.embed(anyList())).thenReturn(new Dtos.EmbedResponse(
                List.of(List.of(0.1, 0.9)),
                "gemini-embedding-2",
                2,
                Map.of("prompt_tokens", 2, "total_tokens", 2)));

        mockMvc.perform(post("/v1/embeddings")
                        .header("Authorization", "Bearer " + QUERY)
                        .header("X-Request-Id", "req-embed-ok")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"model\":\"alias-model\",\"input\":\"hello\"}"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().string("X-Request-Id", "req-embed-ok"))
                .andExpect(jsonPath("$.object").value("list"))
                .andExpect(jsonPath("$.model").value("gemini-embedding-2"))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].object").value("embedding"))
                .andExpect(jsonPath("$.data[0].index").value(0))
                .andExpect(jsonPath("$.data[0].embedding[0]").value(0.1))
                .andExpect(jsonPath("$.data[0].embedding[1]").value(0.9))
                .andExpect(jsonPath("$.usage.prompt_tokens").value(2))
                .andExpect(jsonPath("$.usage.total_tokens").value(2));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> captor = ArgumentCaptor.forClass(List.class);
        verify(aiPythonClient).embed(captor.capture());
        assertThat(captor.getValue()).containsExactly("hello");
    }

    @Test
    void embeddingsArrayPreservesOrderAndFallsBackToRequestedModelOrRagv2() throws Exception {
        when(aiPythonClient.embed(anyList()))
                .thenReturn(new Dtos.EmbedResponse(
                        List.of(List.of(1.0, 0.0), List.of(0.0, 1.0)), " ", 2))
                .thenReturn(new Dtos.EmbedResponse(
                        List.of(List.of(1.0, 0.0)), null, 2));

        mockMvc.perform(post("/v1/embeddings")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"input\":[\"first\",\"second\"],\"model\":\"requested-model\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model").value("requested-model"))
                .andExpect(jsonPath("$.data[0].index").value(0))
                .andExpect(jsonPath("$.data[0].embedding[0]").value(1.0))
                .andExpect(jsonPath("$.data[1].index").value(1))
                .andExpect(jsonPath("$.data[1].embedding[1]").value(1.0))
                .andExpect(jsonPath("$.usage").doesNotExist());

        mockMvc.perform(post("/v1/embeddings")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"input\":[\"first\"],\"model\":\"   \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error.type").value("invalid_request_error"))
                .andExpect(jsonPath("$.error.code").value("validation_error"));

        mockMvc.perform(post("/v1/embeddings")
                        .header("Authorization", "Bearer " + QUERY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"input\":[\"first\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.model").value("ragv2"))
                .andExpect(jsonPath("$.usage").doesNotExist());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> captor = ArgumentCaptor.forClass(List.class);
        verify(aiPythonClient, org.mockito.Mockito.times(2)).embed(captor.capture());
        assertThat(captor.getAllValues().get(0)).containsExactly("first", "second");
        assertThat(captor.getAllValues().get(1)).containsExactly("first");
    }

    @Test
    void embeddingsOmitUsageWhenNullBlankOrEmpty() throws Exception {
        when(aiPythonClient.embed(anyList()))
                .thenReturn(new Dtos.EmbedResponse(List.of(List.of(1.0)), "m", 1, null))
                .thenReturn(new Dtos.EmbedResponse(List.of(List.of(1.0)), "m", 1, Map.of()));

        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post("/v1/embeddings")
                            .header("Authorization", "Bearer " + QUERY)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"input\":\"x\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.usage").doesNotExist())
                    .andExpect(jsonPath("$.model").value("m"));
        }
    }

    @Test
    void embeddingsRejectMismatchedOrEmptyVectorsWith502OpenAiEnvelope() throws Exception {
        List<Dtos.EmbedResponse> badResponses = java.util.Arrays.asList(
                null,
                new Dtos.EmbedResponse(null, "m", 0),
                new Dtos.EmbedResponse(List.of(), "m", 0),
                new Dtos.EmbedResponse(List.of(List.of(1.0)), "m", 1),
                new Dtos.EmbedResponse(List.of(List.of(1.0), List.of()), "m", 1),
                new Dtos.EmbedResponse(java.util.Arrays.asList(List.of(1.0), null), "m", 1)
        );
        for (Dtos.EmbedResponse response : badResponses) {
            when(aiPythonClient.embed(anyList())).thenReturn(response);
            mockMvc.perform(post("/v1/embeddings")
                            .header("Authorization", "Bearer " + QUERY)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"input\":[\"a\",\"b\"]}"))
                    .andExpect(status().isBadGateway())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                    .andExpect(jsonPath("$.error.message").value("Upstream service returned an error."))
                    .andExpect(jsonPath("$.error.type").value("server_error"))
                    .andExpect(jsonPath("$.error.code").value("upstream_unavailable"));
        }
    }

    @Test
    void embeddingsRespectReadAndQueryRoles() throws Exception {
        mockMvc.perform(post("/v1/embeddings")
                        .header("Authorization", "Bearer " + READ)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"input\":\"x\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("forbidden"))
                .andExpect(jsonPath("$.error.type").value("invalid_request_error"));
        verifyNoInteractions(aiPythonClient);
    }

    @Test
    void modelsListsRagv2FirstThenDeduplicatedHealthModels() throws Exception {
        when(aiPythonClient.health()).thenReturn(Map.of(
                "status", "ok",
                "embedding_mode", "cloud",
                "generation_mode", "cloud",
                "effective_embedding_model", "embed-model",
                "effective_text_model", "text-model",
                "secret_key", "must-not-leak"));
        mockMvc.perform(get("/v1/models")
                        .header("Authorization", "Bearer " + READ)
                        .header("X-Request-Id", "req-models"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().string("X-Request-Id", "req-models"))
                .andExpect(jsonPath("$.object").value("list"))
                .andExpect(jsonPath("$.data.length()").value(3))
                .andExpect(jsonPath("$.data[0].id").value("ragv2"))
                .andExpect(jsonPath("$.data[0].object").value("model"))
                .andExpect(jsonPath("$.data[0].created").value(0))
                .andExpect(jsonPath("$.data[0].owned_by").value("hybrid-rag-engine-v2"))
                .andExpect(jsonPath("$.data[1].id").value("embed-model"))
                .andExpect(jsonPath("$.data[2].id").value("text-model"))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("must-not-leak"))));
    }

    @Test
    void modelsDeduplicatesAndSkipsRagv2BlankAndNonStringEntries() throws Exception {
        when(aiPythonClient.health()).thenReturn(Map.of(
                "status", "ok",
                "embedding_mode", "cloud",
                "generation_mode", "cloud",
                "effective_embedding_model", "ragv2",
                "effective_text_model", "shared-model"));
        mockMvc.perform(get("/v1/models").header("Authorization", "Bearer " + READ))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].id").value("ragv2"))
                .andExpect(jsonPath("$.data[1].id").value("shared-model"));

        when(aiPythonClient.health()).thenReturn(Map.of(
                "status", "ok",
                "embedding_mode", "cloud",
                "generation_mode", "cloud",
                "effective_embedding_model", "shared-model",
                "effective_text_model", "shared-model"));
        mockMvc.perform(get("/v1/models").header("Authorization", "Bearer " + READ))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].id").value("ragv2"))
                .andExpect(jsonPath("$.data[1].id").value("shared-model"));

        when(aiPythonClient.health()).thenReturn(Map.of(
                "status", "ok",
                "embedding_mode", "cloud",
                "generation_mode", "cloud",
                "effective_embedding_model", " ",
                "effective_text_model", 42));
        mockMvc.perform(get("/v1/models").header("Authorization", "Bearer " + READ))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value("ragv2"));
    }

    @Test
    void modelsAdvertiseOnlyEffectiveModelsPerMode() throws Exception {
        when(aiPythonClient.health()).thenReturn(Map.of(
                "status", "ok",
                "embedding_mode", "demo",
                "generation_mode", "demo",
                "embedding_model", "cloud-embed-should-not-appear",
                "text_model", "cloud-text-should-not-appear",
                "effective_embedding_model", "demo-embedding-384",
                "effective_text_model", "demo-extractive"));
        mockMvc.perform(get("/v1/models").header("Authorization", "Bearer " + READ))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value("ragv2"));

        when(aiPythonClient.health()).thenReturn(Map.of(
                "status", "ok",
                "embedding_mode", "ollama",
                "generation_mode", "demo",
                "embedding_model", "cloud-embed-should-not-appear",
                "effective_embedding_model", "qwen3-embedding:4b",
                "effective_text_model", "demo-extractive"));
        mockMvc.perform(get("/v1/models").header("Authorization", "Bearer " + READ))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(2))
                .andExpect(jsonPath("$.data[0].id").value("ragv2"))
                .andExpect(jsonPath("$.data[1].id").value("qwen3-embedding:4b"));

        when(aiPythonClient.health()).thenReturn(Map.of(
                "status", "ok",
                "embedding_mode", "unknown",
                "generation_mode", "unknown",
                "effective_embedding_model", "should-not-appear",
                "effective_text_model", "should-not-appear-either"));
        mockMvc.perform(get("/v1/models").header("Authorization", "Bearer " + READ))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value("ragv2"));
    }

    @Test
    void modelsFallBackToRagv2WhenAiPythonFailsOrUnreachable() throws Exception {
        when(aiPythonClient.health()).thenThrow(new RuntimeException("connection refused secret"));
        mockMvc.perform(get("/v1/models").header("Authorization", "Bearer " + READ))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.object").value("list"))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value("ragv2"))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("secret"))));

        org.mockito.Mockito.doReturn(null).when(aiPythonClient).health();
        mockMvc.perform(get("/v1/models").header("Authorization", "Bearer " + READ))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1));

        org.mockito.Mockito.doReturn(Map.of(
                "status", "unreachable",
                "embedding_model", "should-not-appear",
                "text_model", "should-not-appear-either")).when(aiPythonClient).health();
        mockMvc.perform(get("/v1/models").header("Authorization", "Bearer " + READ))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value("ragv2"));
    }

    @Test
    void modelsAllowReadAndBroaderRoles() throws Exception {
        when(aiPythonClient.health()).thenReturn(Map.of("status", "ok"));
        for (String key : new String[]{READ, QUERY, "admin-key-0123456789abcdef0123456789abcdef"}) {
            mockMvc.perform(get("/v1/models").header("Authorization", "Bearer " + key))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data[0].id").value("ragv2"));
        }
    }
}
