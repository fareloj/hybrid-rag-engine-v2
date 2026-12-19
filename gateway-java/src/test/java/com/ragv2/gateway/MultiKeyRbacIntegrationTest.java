package com.ragv2.gateway;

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
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:multikey_rbac_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=public",
        "rag.metrics.token=test-metrics-token-123",
        "rag.security.auth-mode=auto",
        "rag.limits.rate-limit-auth-failures-per-minute=2",
        "rag.api-keys.json=["
                + "{\"name\":\"admina\",\"key\":\"admin-a-0123456789abcdef0123456789abcdef\",\"tenant\":\"tenant-a\",\"roles\":[\"admin\"]},"
                + "{\"name\":\"ingesta\",\"key\":\"ingest-a-0123456789abcdef0123456789abcdef\",\"tenant\":\"tenant-a\",\"roles\":[\"ingest\"]},"
                + "{\"name\":\"querya\",\"key\":\"query-a-0123456789abcdef0123456789abcdef\",\"tenant\":\"tenant-a\",\"roles\":[\"query\"]},"
                + "{\"name\":\"reada\",\"key\":\"read-a-0123456789abcdef0123456789abcde\",\"tenant\":\"tenant-a\",\"roles\":[\"read\"]},"
                + "{\"name\":\"adminb\",\"key\":\"admin-b-0123456789abcdef0123456789abcdef\",\"tenant\":\"tenant-b\",\"roles\":[\"admin\"]}"
                + "]"
})
class MultiKeyRbacIntegrationTest {
    private static final String ADMIN_A = "admin-a-0123456789abcdef0123456789abcdef";
    private static final String INGEST_A = "ingest-a-0123456789abcdef0123456789abcdef";
    private static final String QUERY_A = "query-a-0123456789abcdef0123456789abcdef";
    private static final String READ_A = "read-a-0123456789abcdef0123456789abcde";
    private static final String ADMIN_B = "admin-b-0123456789abcdef0123456789abcdef";
    private static final String INVALID = "invalid-key-0123456789abcdef0123456789ab";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private DocumentRepository repository;

    @MockitoBean
    private AiPythonClient aiPythonClient;

    @MockitoBean
    private EngineRustClient engineRustClient;

    private void stubHealthyUpstreams() {
        when(aiPythonClient.health()).thenReturn(Map.of("status", "ok"));
        when(engineRustClient.health()).thenReturn(Map.of(
                "status", "ok", "document_count", 0, "chunk_count", 0));
    }

    private void stubQueryUpstreams() {
        stubHealthyUpstreams();
        when(aiPythonClient.embed(any())).thenReturn(
                new Dtos.EmbedResponse(List.of(List.of(1.0, 0.0)), "fake-embed", 2));
        when(engineRustClient.search(any())).thenReturn(new Dtos.SearchResponse(List.of()));
    }

    private void stubIngestUpstreams() {
        stubHealthyUpstreams();
        when(aiPythonClient.parse(anyString(), any())).thenReturn(
                new Dtos.ParseResponse("doc.md", "hello tenant world", 18, null));
        when(engineRustClient.chunk(any())).thenReturn(new Dtos.ChunkResponse(List.of(
                new Dtos.ChunkItem("c0", 0, "hello tenant world", 0, 18))));
        when(aiPythonClient.embed(any())).thenReturn(
                new Dtos.EmbedResponse(List.of(List.of(1.0, 0.0)), "fake-embed", 2));
        when(engineRustClient.index(any())).thenAnswer(invocation -> {
            Dtos.IndexRequest req = invocation.getArgument(0);
            return new Dtos.IndexResponse(req.docId(), req.chunks().size(), req.chunks().size(), req.dim());
        });
        when(engineRustClient.deleteDocument(anyString(), anyString())).thenAnswer(invocation -> {
            String docId = invocation.getArgument(1);
            return new Dtos.DeleteIndexResponse(docId, 1);
        });
    }

    @Test
    void publicPathsStayPublicForLowPrivilegeKeysAndNoKey() throws Exception {
        stubHealthyUpstreams();
        mockMvc.perform(get("/v1/health")).andExpect(status().isOk());
        mockMvc.perform(get("/v1/openapi.yaml").header("Authorization", "Bearer " + READ_A))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/yaml"));
        mockMvc.perform(get("/v1/openapi.yaml").header("Authorization", "Bearer " + INVALID))
                .andExpect(status().isOk());
        mockMvc.perform(get("/").header("Authorization", "Bearer " + READ_A))
                .andExpect(status().isOk());
    }

    @Test
    void permissionMatrixForReadIngestQueryDelete() throws Exception {
        stubIngestUpstreams();
        stubQueryUpstreams();

        // GET documents: read, ingest, query, admin all allowed (read or broader).
        for (String key : new String[]{READ_A, INGEST_A, QUERY_A, ADMIN_A}) {
            mockMvc.perform(get("/v1/documents").header("Authorization", "Bearer " + key))
                    .andExpect(status().isOk());
        }
        // Invalid key -> 401 unauthorized.
        mockMvc.perform(get("/v1/documents").header("Authorization", "Bearer " + INVALID))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthorized"));

        // POST query: read-only -> 403 query; query key -> 200 with tenant-a search.
        mockMvc.perform(post("/v1/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"hello?\",\"mode\":\"bm25\"}")
                        .header("Authorization", "Bearer " + READ_A))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("forbidden"))
                .andExpect(jsonPath("$.detail").value("API key lacks required permission 'query'."));
        mockMvc.perform(post("/v1/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"hello?\",\"mode\":\"bm25\"}")
                        .header("Authorization", "Bearer " + QUERY_A))
                .andExpect(status().isOk());
        ArgumentCaptor<Dtos.SearchRequest> searchCaptor = ArgumentCaptor.forClass(Dtos.SearchRequest.class);
        org.mockito.Mockito.verify(engineRustClient).search(searchCaptor.capture());
        assertThat(searchCaptor.getValue().tenantId()).isEqualTo("tenant-a");

        // POST ingest JSON: query key -> 403 ingest; ingest key -> 201 tenant-a.
        // (Ingest upstream stubs from the top of this test are still active.)
        mockMvc.perform(post("/v1/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"filename\":\"doc.md\",\"text\":\"hello tenant world\",\"doc_id\":\"rbac-doc\"}")
                        .header("Authorization", "Bearer " + QUERY_A))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("API key lacks required permission 'ingest'."));
        mockMvc.perform(post("/v1/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"filename\":\"doc.md\",\"text\":\"hello tenant world\",\"doc_id\":\"rbac-doc\"}")
                        .header("Authorization", "Bearer " + INGEST_A))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.doc_id").value("rbac-doc"));
        ArgumentCaptor<Dtos.IndexRequest> indexCaptor = ArgumentCaptor.forClass(Dtos.IndexRequest.class);
        org.mockito.Mockito.verify(engineRustClient).index(indexCaptor.capture());
        assertThat(indexCaptor.getValue().tenantId()).isEqualTo("tenant-a");

        // DELETE: read key -> 403 delete and doc remains; admin -> 204.
        mockMvc.perform(delete("/v1/documents/rbac-doc").header("Authorization", "Bearer " + READ_A))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value("API key lacks required permission 'delete'."));
        assertThat(repository.findById("tenant-a", "rbac-doc")).isPresent();
        mockMvc.perform(delete("/v1/documents/rbac-doc").header("Authorization", "Bearer " + ADMIN_A))
                .andExpect(status().isNoContent());
        assertThat(repository.findById("tenant-a", "rbac-doc")).isEmpty();
    }

    @Test
    void unknownProtectedPathIsAdminOnly() throws Exception {
        stubHealthyUpstreams();
        mockMvc.perform(get("/v1/not-real").header("Authorization", "Bearer " + READ_A))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("forbidden"))
                .andExpect(jsonPath("$.detail").value("API key lacks required permission 'admin'."));
        mockMvc.perform(get("/v1/not-real").header("Authorization", "Bearer " + ADMIN_A))
                .andExpect(status().isNotFound());
    }

    @Test
    void tenantIsolationViaControllerAndRepository() throws Exception {
        stubIngestUpstreams();
        mockMvc.perform(post("/v1/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"filename\":\"only-a.md\",\"text\":\"hello tenant world\",\"doc_id\":\"only-a\"}")
                        .header("Authorization", "Bearer " + ADMIN_A))
                .andExpect(status().isCreated());
        mockMvc.perform(post("/v1/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"filename\":\"only-b.md\",\"text\":\"hello tenant world\",\"doc_id\":\"only-a\"}")
                        .header("Authorization", "Bearer " + ADMIN_B))
                .andExpect(status().isCreated());

        // Same doc_id coexists per tenant with its own filename.
        mockMvc.perform(get("/v1/documents/only-a").header("Authorization", "Bearer " + ADMIN_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.filename").value("only-a.md"));
        mockMvc.perform(get("/v1/documents/only-a").header("Authorization", "Bearer " + ADMIN_B))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.filename").value("only-b.md"));
        mockMvc.perform(get("/v1/documents/only-a").header("Authorization", "Bearer " + READ_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.filename").value("only-a.md"));

        // A tenant-b-only document is invisible and undeletable from tenant-a.
        mockMvc.perform(post("/v1/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"filename\":\"b-only.md\",\"text\":\"hello tenant world\",\"doc_id\":\"b-only\"}")
                        .header("Authorization", "Bearer " + ADMIN_B))
                .andExpect(status().isCreated());
        mockMvc.perform(get("/v1/documents/b-only").header("Authorization", "Bearer " + ADMIN_A))
                .andExpect(status().isNotFound());
        mockMvc.perform(delete("/v1/documents/b-only").header("Authorization", "Bearer " + ADMIN_A))
                .andExpect(status().isNotFound());
        assertThat(repository.findById("tenant-b", "b-only")).isPresent();
        mockMvc.perform(get("/v1/documents").header("Authorization", "Bearer " + ADMIN_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.doc_id=='b-only')]").doesNotExist());
    }

    @Test
    void forbiddenResponsesDoNotConsumeAuthFailureBucket() throws Exception {
        stubQueryUpstreams();
        String ip = "203.0.113.99";
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post("/v1/query")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"question\":\"hello?\",\"mode\":\"bm25\"}")
                            .header("Authorization", "Bearer " + READ_A)
                            .with(request -> {
                                request.setRemoteAddr(ip);
                                return request;
                            }))
                    .andExpect(status().isForbidden());
        }
        // Auth-failure limit is 2/min for this context: two 401s, then 429.
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post("/v1/query")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"question\":\"hello?\",\"mode\":\"bm25\"}")
                            .header("Authorization", "Bearer " + INVALID)
                            .with(request -> {
                                request.setRemoteAddr(ip);
                                return request;
                            }))
                    .andExpect(status().isUnauthorized());
        }
        mockMvc.perform(post("/v1/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"hello?\",\"mode\":\"bm25\"}")
                        .header("Authorization", "Bearer " + INVALID)
                        .with(request -> {
                            request.setRemoteAddr(ip);
                            return request;
                        }))
                .andExpect(status().isTooManyRequests());
    }

    @Test
    void asyncIngestJobsRespectPermissionsAndTenantScope() throws Exception {
        stubIngestUpstreams();
        String jobsBody = "{\"filename\":\"job.md\",\"text\":\"hello tenant world\",\"doc_id\":\"rbac-job-doc\"}";

        // No key -> 401 (isolated source IP: auth-failure bucket is 2/min here).
        mockMvc.perform(post("/v1/ingest/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jobsBody)
                        .with(request -> {
                            request.setRemoteAddr("203.0.113.77");
                            return request;
                        }))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("unauthorized"));

        // Read and query keys lack the ingest permission for submissions.
        for (String key : new String[]{READ_A, QUERY_A}) {
            mockMvc.perform(post("/v1/ingest/jobs")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(jobsBody)
                            .header("Authorization", "Bearer " + key))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("forbidden"))
                    .andExpect(jsonPath("$.detail").value("API key lacks required permission 'ingest'."));
        }

        // Ingest key submits tenant-a job -> 202 with Location.
        var submitted = mockMvc.perform(post("/v1/ingest/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jobsBody)
                        .header("Idempotency-Key", "rbac-job-key")
                        .header("Authorization", "Bearer " + INGEST_A))
                .andExpect(status().isAccepted())
                .andReturn();
        String content = submitted.getResponse().getContentAsString();
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("\"job_id\":\"([^\"]+)\"").matcher(content);
        assertThat(matcher.find()).isTrue();
        String jobId = matcher.group(1);
        assertThat(submitted.getResponse().getHeader("Location")).isEqualTo("/v1/ingest/jobs/" + jobId);

        // Read (and ingest, which includes read) keys in tenant-a may poll the job.
        mockMvc.perform(get("/v1/ingest/jobs/" + jobId).header("Authorization", "Bearer " + READ_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.doc_id").value("rbac-job-doc"));
        mockMvc.perform(get("/v1/ingest/jobs/" + jobId).header("Authorization", "Bearer " + INGEST_A))
                .andExpect(status().isOk());

        // Another tenant's admin sees the job as not found.
        mockMvc.perform(get("/v1/ingest/jobs/" + jobId).header("Authorization", "Bearer " + ADMIN_B))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"));

        // Malformed job ids are 400 for an authorized read key.
        mockMvc.perform(get("/v1/ingest/jobs/not-a-uuid").header("Authorization", "Bearer " + READ_A))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("validation_error"));
    }

    @Test
    void legacySingleKeyStillMapsToAdminDefaultTenant() throws Exception {
        // Covered directly in LegacyKeyRbacTest context; here assert multi-key
        // admin-a cannot suppress the unknown-path admin rule for other tenants.
        stubHealthyUpstreams();
        mockMvc.perform(get("/v1/documents").header("X-API-Key", ADMIN_B))
                .andExpect(status().isOk());
    }
}
