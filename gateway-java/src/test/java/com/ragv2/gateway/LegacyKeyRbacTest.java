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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:legacy_key_rbac_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=public",
        "rag.metrics.token=test-metrics-token-123",
        "rag.security.auth-mode=auto",
        "rag.security.api-key=legacy-current-0123456789abcdef0123456789ab",
        "rag.security.api-key-previous=legacy-previous-0123456789abcdef0123456"
})
class LegacyKeyRbacTest {
    private static final String CURRENT = "legacy-current-0123456789abcdef0123456789ab";
    private static final String PREVIOUS = "legacy-previous-0123456789abcdef0123456";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AiPythonClient aiPythonClient;

    @MockitoBean
    private EngineRustClient engineRustClient;

    @Test
    void legacyKeysActAsDefaultTenantAdmins() throws Exception {
        when(aiPythonClient.health()).thenReturn(Map.of("status", "ok"));
        when(engineRustClient.health()).thenReturn(Map.of(
                "status", "ok", "document_count", 0, "chunk_count", 0));
        when(aiPythonClient.embed(any())).thenReturn(
                new Dtos.EmbedResponse(List.of(List.of(1.0, 0.0)), "fake-embed", 2));
        when(engineRustClient.search(any())).thenReturn(new Dtos.SearchResponse(List.of()));

        for (String key : new String[]{CURRENT, PREVIOUS}) {
            mockMvc.perform(get("/v1/documents").header("Authorization", "Bearer " + key))
                    .andExpect(status().isOk());
            mockMvc.perform(post("/v1/query")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"question\":\"hello?\",\"mode\":\"bm25\"}")
                            .header("Authorization", "Bearer " + key))
                    .andExpect(status().isOk());
        }

        ArgumentCaptor<Dtos.SearchRequest> captor = ArgumentCaptor.forClass(Dtos.SearchRequest.class);
        verify(engineRustClient, org.mockito.Mockito.atLeastOnce()).search(captor.capture());
        assertThat(captor.getAllValues()).allSatisfy(req ->
                assertThat(req.tenantId()).isEqualTo("default"));
    }
}
