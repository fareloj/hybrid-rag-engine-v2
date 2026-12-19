package com.ragv2.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.repository.DocumentRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:legacy_api_rbac_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=public",
        "rag.metrics.token=test-metrics-token-123",
        "rag.security.auth-mode=auto",
        "rag.api-keys.json=["
                + "{\"name\":\"admina\",\"key\":\"admin-a-0123456789abcdef0123456789abcdef\",\"tenant\":\"tenant-a\",\"roles\":[\"admin\"]},"
                + "{\"name\":\"ingesta\",\"key\":\"ingest-a-0123456789abcdef0123456789abcdef\",\"tenant\":\"tenant-a\",\"roles\":[\"ingest\"]},"
                + "{\"name\":\"querya\",\"key\":\"query-a-0123456789abcdef0123456789abcdef\",\"tenant\":\"tenant-a\",\"roles\":[\"query\"]},"
                + "{\"name\":\"reada\",\"key\":\"read-a-0123456789abcdef0123456789abcde\",\"tenant\":\"tenant-a\",\"roles\":[\"read\"]},"
                + "{\"name\":\"adminb\",\"key\":\"admin-b-0123456789abcdef0123456789abcdef\",\"tenant\":\"tenant-b\",\"roles\":[\"admin\"]}"
                + "]"
})
class LegacyApiRbacIntegrationTest {
    private static final String ADMIN_A = "admin-a-0123456789abcdef0123456789abcdef";
    private static final String INGEST_A = "ingest-a-0123456789abcdef0123456789abcdef";
    private static final String QUERY_A = "query-a-0123456789abcdef0123456789abcdef";
    private static final String READ_A = "read-a-0123456789abcdef0123456789abcde";
    private static final String ADMIN_B = "admin-b-0123456789abcdef0123456789abcdef";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private DocumentRepository repository;

    @MockitoBean
    private AiPythonClient aiPythonClient;

    @MockitoBean
    private EngineRustClient engineRustClient;

    private void stubUpstreams() {
        when(aiPythonClient.health()).thenReturn(Map.of("status", "ok"));
        when(engineRustClient.health()).thenReturn(Map.of(
                "status", "ok", "document_count", 0, "chunk_count", 0));
        when(aiPythonClient.parse(anyString(), any(byte[].class))).thenAnswer(invocation -> {
            String filename = invocation.getArgument(0);
            byte[] bytes = invocation.getArgument(1);
            String text = new String(bytes, StandardCharsets.UTF_8);
            return new Dtos.ParseResponse(filename, text, text.length(), null);
        });
        when(engineRustClient.chunk(any())).thenAnswer(invocation -> {
            Dtos.ChunkRequest req = invocation.getArgument(0);
            return new Dtos.ChunkResponse(List.of(
                    new Dtos.ChunkItem(req.docId() + "#chunk-0", 0, req.text(), 0, req.text().length())));
        });
        when(aiPythonClient.embed(any())).thenReturn(
                new Dtos.EmbedResponse(List.of(List.of(1.0, 0.0)), "fake-embed", 2));
        when(engineRustClient.index(any())).thenAnswer(invocation -> {
            Dtos.IndexRequest req = invocation.getArgument(0);
            return new Dtos.IndexResponse(req.docId(), req.chunks().size(), req.chunks().size(), req.dim());
        });
        when(engineRustClient.search(any())).thenReturn(new Dtos.SearchResponse(List.of()));
        when(engineRustClient.deleteDocument(anyString(), anyString())).thenAnswer(invocation -> {
            String docId = invocation.getArgument(1);
            return new Dtos.DeleteIndexResponse(docId, 1);
        });
    }

    private String upload(String key, String filename) throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", filename, "text/markdown", "legacy api tenant content".getBytes(StandardCharsets.UTF_8));
        MvcResult result = mockMvc.perform(multipart("/api/documents").file(file)
                        .header("Authorization", "Bearer " + key))
                .andExpect(status().isCreated())
                .andReturn();
        JsonNode body = MAPPER.readTree(result.getResponse().getContentAsString());
        return body.path("document").path("doc_id").asText();
    }

    @Test
    void legacyApiEnforcesTenantIsolationAndPermissions() throws Exception {
        stubUpstreams();

        String docA = upload(ADMIN_A, "tenant-a.md");
        assertThat(repository.findById("tenant-a", docA)).isPresent();
        assertThat(repository.findById("default", docA)).isEmpty();
        assertThat(repository.findById("tenant-b", docA)).isEmpty();

        // List is tenant-scoped: admin-b cannot see tenant-a's document.
        mockMvc.perform(get("/api/documents").header("Authorization", "Bearer " + ADMIN_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.doc_id=='" + docA + "')]").exists());
        mockMvc.perform(get("/api/documents").header("Authorization", "Bearer " + ADMIN_B))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.doc_id=='" + docA + "')]").doesNotExist());

        // Read-ish roles may list (read permission via read/ingest/query/admin).
        for (String key : new String[]{READ_A, INGEST_A, QUERY_A}) {
            mockMvc.perform(get("/api/documents").header("Authorization", "Bearer " + key))
                    .andExpect(status().isOk());
        }

        // Query: read/ingest keys are forbidden; admin passes and search is tenant-scoped.
        String queryBody = "{\"question\":\"hello?\",\"mode\":\"bm25\"}";
        for (String key : new String[]{READ_A, INGEST_A}) {
            mockMvc.perform(post("/api/query")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(queryBody)
                            .header("Authorization", "Bearer " + key))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("forbidden"))
                    .andExpect(jsonPath("$.detail").value("API key lacks required permission 'query'."));
        }
        mockMvc.perform(post("/api/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(queryBody)
                        .header("Authorization", "Bearer " + ADMIN_A))
                .andExpect(status().isOk());
        ArgumentCaptor<Dtos.SearchRequest> searchCaptor = ArgumentCaptor.forClass(Dtos.SearchRequest.class);
        org.mockito.Mockito.verify(engineRustClient).search(searchCaptor.capture());
        assertThat(searchCaptor.getValue().tenantId()).isEqualTo("tenant-a");

        // Ingest: query/read keys forbidden with exact ingest detail.
        for (String key : new String[]{QUERY_A, READ_A}) {
            MockMultipartFile file = new MockMultipartFile(
                    "file", "nope.md", "text/markdown", "content".getBytes(StandardCharsets.UTF_8));
            mockMvc.perform(multipart("/api/documents").file(file)
                            .header("Authorization", "Bearer " + key))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.detail").value("API key lacks required permission 'ingest'."));
        }

        // Delete: non-admin keys forbidden and document remains; admin deletes (204).
        for (String key : new String[]{READ_A, INGEST_A, QUERY_A}) {
            mockMvc.perform(delete("/api/documents/" + docA).header("Authorization", "Bearer " + key))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.detail").value("API key lacks required permission 'delete'."));
            assertThat(repository.findById("tenant-a", docA)).isPresent();
        }
        mockMvc.perform(delete("/api/documents/" + docA).header("Authorization", "Bearer " + ADMIN_A))
                .andExpect(status().isNoContent());
        assertThat(repository.findById("tenant-a", docA)).isEmpty();
    }
}
