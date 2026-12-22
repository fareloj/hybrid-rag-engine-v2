package com.ragv2.gateway;

import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.model.UpstreamServiceException;
import com.ragv2.gateway.service.IngestConcurrencyGuard;
import com.ragv2.gateway.service.IngestJobService;
import com.ragv2.gateway.security.ApiKeyIdentity;
import com.ragv2.gateway.security.ApiKeyRegistry;
import com.ragv2.gateway.service.GatewayMetrics;
import com.ragv2.gateway.service.HealthProbeService;
import com.ragv2.gateway.service.RagOrchestrator;
import com.ragv2.gateway.service.ReadinessService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest
@TestPropertySource(properties = "rag.security.exposure=local")
class ApiControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private RagOrchestrator orchestrator;

    @MockitoBean
    private GatewayMetrics gatewayMetrics;

    @MockitoBean
    private IngestConcurrencyGuard ingestConcurrencyGuard;

    @MockitoBean
    private ApiKeyRegistry apiKeyRegistry;

    @MockitoBean
    private IngestJobService ingestJobService;

    @MockitoBean
    private com.ragv2.gateway.client.AiPythonClient aiPythonClient;

    @MockitoBean
    private ReadinessService readinessService;

    @MockitoBean
    private HealthProbeService healthProbeService;

    @BeforeEach
    void stubLocalAnonymous() {
        when(apiKeyRegistry.localAnonymous()).thenReturn(ApiKeyIdentity.localAnonymous());
    }

    @Test
    void returns400WhenQuestionBlank() throws Exception {
        when(orchestrator.query(anyString(), any())).thenThrow(new IllegalArgumentException("Question must not be empty."));

        mockMvc.perform(post("/api/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Question must not be empty."));
    }

    @Test
    void mapsUpstream402FromAiPythonCleanly() throws Exception {
        when(orchestrator.query(anyString(), any())).thenThrow(new UpstreamServiceException(402, "ai-python", "Your balance is empty"));

        mockMvc.perform(post("/api/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"teste\"}"))
                .andExpect(status().isPaymentRequired())
                .andExpect(jsonPath("$.service").value("ai-python"))
                .andExpect(jsonPath("$.detail").value("Your balance is empty"));
    }

    @Test
    void uploadsDocumentAndReturns201WithTimings() throws Exception {
        Dtos.DocumentRecord doc = new Dtos.DocumentRecord(
                "doc-1", "sample.md", "text/markdown", 12L, "READY", 1, null, Instant.now()
        );
        when(orchestrator.ingest(anyString(), any(), any(), any())).thenReturn(
                new Dtos.IngestResponse(doc, new Dtos.IngestTimings(5, 1, 80, 2, 88))
        );

        MockMultipartFile file = new MockMultipartFile("file", "sample.md", "text/markdown", "hello world!".getBytes());
        mockMvc.perform(multipart("/api/documents").file(file))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.document.doc_id").value("doc-1"))
                .andExpect(jsonPath("$.timings_ms.chunk").value(1));
    }

    @Test
    void listsDocuments() throws Exception {
        when(orchestrator.listDocuments(anyString())).thenReturn(List.of());
        mockMvc.perform(get("/api/documents"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$").isArray());
    }
}
