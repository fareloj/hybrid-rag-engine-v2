package com.ragv2.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.model.IngestJobStatus;
import com.ragv2.gateway.repository.IngestJobRepository;
import com.ragv2.gateway.service.IngestJobService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:v1_jobs_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local",
        "rag.limits.rate-limit-query-per-minute=10000",
        "rag.limits.rate-limit-ingest-per-minute=10000",
        "rag.limits.rate-limit-auth-failures-per-minute=10000",
        "rag.limits.max-ingest-json-bytes=1024"
})
class V1IngestJobsTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Instant NOW = Instant.parse("2026-06-01T10:00:00Z");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private IngestJobRepository jobRepository;

    @Autowired
    private IngestJobService jobService;

    @MockitoBean
    private AiPythonClient aiPythonClient;

    @MockitoBean
    private EngineRustClient engineRustClient;

    @BeforeEach
    void setUp() throws Exception {
        // Drain first: a worker still processing a previous test's job must finish
        // (and reach a terminal state) before its rows are deleted and the
        // upstream mocks are reset, otherwise it can observe reset mocks.
        awaitWorkerIdle();
        jdbcTemplate.update("DELETE FROM ingest_jobs");
        jdbcTemplate.update("DELETE FROM documents");
        lenient().when(aiPythonClient.parse(anyString(), any(byte[].class)))
                .thenAnswer(invocation -> {
                    String text = new String(invocation.getArgument(1), StandardCharsets.UTF_8);
                    return new Dtos.ParseResponse(invocation.getArgument(0), text, text.length(), null);
                });
        lenient().when(engineRustClient.chunk(any())).thenAnswer(invocation -> {
            Dtos.ChunkRequest request = invocation.getArgument(0);
            return new Dtos.ChunkResponse(List.of(new Dtos.ChunkItem(
                    request.docId() + "#chunk-0", 0, request.text(), 0, request.text().length())));
        });
        lenient().when(aiPythonClient.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            List<List<Double>> vectors = texts.stream().map(ignored -> List.of(1.0, 0.0)).toList();
            return new Dtos.EmbedResponse(vectors, "fake-embed", 2);
        });
        lenient().when(engineRustClient.index(any())).thenAnswer(invocation -> {
            Dtos.IndexRequest request = invocation.getArgument(0);
            return new Dtos.IndexResponse(request.docId(), request.chunks().size(), request.chunks().size(), request.dim());
        });
        lenient().when(engineRustClient.deleteDocument(anyString(), anyString()))
                .thenAnswer(invocation -> new Dtos.DeleteIndexResponse(invocation.getArgument(1), 1));
    }

    @AfterEach
    void tearDown() throws Exception {
        // No test leaves a queued/running job behind for the next test's mock reset.
        awaitWorkerIdle();
    }

    private void awaitWorkerIdle() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (jobRepository.countQueued() == 0 && jobRepository.countByStatus(IngestJobStatus.RUNNING) == 0) {
                return;
            }
            Thread.sleep(20);
        }
    }

    private int jobRowCount() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ingest_jobs", Integer.class);
    }

    private MvcResult postJobsJson(String body, String idempotencyKey) throws Exception {
        var builder = post("/v1/ingest/jobs").contentType(MediaType.APPLICATION_JSON).content(body);
        if (idempotencyKey != null) {
            builder = builder.header("Idempotency-Key", idempotencyKey);
        }
        return mockMvc.perform(builder).andReturn();
    }

    private JsonNode getJob(String jobId) throws Exception {
        MvcResult result = mockMvc.perform(get("/v1/ingest/jobs/" + jobId))
                .andExpect(status().isOk())
                .andReturn();
        return MAPPER.readTree(result.getResponse().getContentAsString());
    }

    private JsonNode awaitJobStatus(String jobId, String expectedStatus) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        JsonNode last = null;
        while (System.nanoTime() < deadline) {
            last = getJob(jobId);
            if (expectedStatus.equals(last.path("status").asText())) {
                return last;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Timed out waiting for job status " + expectedStatus + "; last=" + last);
    }

    @Test
    void jsonSubmitReturns202LocationAndQueuedBodyThenSucceeds() throws Exception {
        String body = "{\"text\":\"Async hello world.\",\"filename\":\"notes.md\",\"doc_id\":\"job-doc-1\","
                + "\"metadata\":{\"source\":\"test\"}}";
        MvcResult result = postJobsJson(body, "json-key-1");

        assertThat(result.getResponse().getStatus()).isEqualTo(202);
        assertThat(result.getResponse().getHeader("Idempotent-Replayed")).isNull();
        JsonNode response = MAPPER.readTree(result.getResponse().getContentAsString());
        assertThat(response.path("job_id").asText()).matches("[0-9a-fA-F-]{36}");
        assertThat(result.getResponse().getHeader("Location"))
                .isEqualTo("/v1/ingest/jobs/" + response.path("job_id").asText());
        assertThat(response.path("status").asText()).isEqualTo("queued");
        assertThat(response.path("doc_id").asText()).isEqualTo("job-doc-1");
        assertThat(response.path("filename").asText()).isEqualTo("notes.md");
        assertThat(response.path("stage").isNull()).isTrue();
        assertThat(response.path("created_at").isTextual()).isTrue();

        JsonNode done = awaitJobStatus(response.path("job_id").asText(), "succeeded");
        assertThat(done.path("chunks").asInt()).isEqualTo(1);
        assertThat(done.path("created").asBoolean()).isTrue();
        assertThat(done.path("error").isNull()).isTrue();

        JsonNode document = MAPPER.readTree(mockMvc.perform(get("/v1/documents/job-doc-1"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(document.path("metadata").path("source").asText()).isEqualTo("test");
    }

    @Test
    void multipartSubmitReturns202WithMetadataAndSucceeds() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "guide.md", "text/markdown",
                "Multipart async text.".getBytes(StandardCharsets.UTF_8));
        MvcResult result = mockMvc.perform(multipart("/v1/ingest/jobs")
                        .file(file)
                        .param("doc_id", "job-doc-mp")
                        .param("metadata", "{\"source\":\"mp\"}"))
                .andExpect(status().isAccepted())
                .andReturn();

        JsonNode response = MAPPER.readTree(result.getResponse().getContentAsString());
        assertThat(response.path("status").asText()).isEqualTo("queued");
        assertThat(response.path("doc_id").asText()).isEqualTo("job-doc-mp");
        assertThat(result.getResponse().getHeader("Location"))
                .isEqualTo("/v1/ingest/jobs/" + response.path("job_id").asText());

        awaitJobStatus(response.path("job_id").asText(), "succeeded");
        JsonNode document = MAPPER.readTree(mockMvc.perform(get("/v1/documents/job-doc-mp"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(document.path("metadata").path("source").asText()).isEqualTo("mp");
    }

    @Test
    void replayReturns200WithHeaderSameJobAndOriginalAutoDocId() throws Exception {
        String body = "{\"text\":\"Replay me.\",\"filename\":\"notes.md\"}";
        MvcResult first = postJobsJson(body, "replay-http-key");
        assertThat(first.getResponse().getStatus()).isEqualTo(202);
        JsonNode firstBody = MAPPER.readTree(first.getResponse().getContentAsString());
        assertThat(first.getResponse().getHeader("Idempotent-Replayed")).isNull();

        MvcResult second = postJobsJson(body, "replay-http-key");
        assertThat(second.getResponse().getStatus()).isEqualTo(200);
        assertThat(second.getResponse().getHeader("Idempotent-Replayed")).isEqualTo("true");
        JsonNode secondBody = MAPPER.readTree(second.getResponse().getContentAsString());
        assertThat(secondBody.path("job_id").asText()).isEqualTo(firstBody.path("job_id").asText());
        assertThat(secondBody.path("doc_id").asText()).isEqualTo(firstBody.path("doc_id").asText());
        assertThat(second.getResponse().getHeader("Location"))
                .isEqualTo("/v1/ingest/jobs/" + firstBody.path("job_id").asText());
        assertThat(jobRowCount()).isEqualTo(1);
    }

    @Test
    void sameKeyDifferentBodyReturns409Conflict() throws Exception {
        MvcResult first = postJobsJson("{\"text\":\"One.\",\"filename\":\"notes.md\"}", "conflict-http-key");
        assertThat(first.getResponse().getStatus()).isEqualTo(202);

        mockMvc.perform(post("/v1/ingest/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Idempotency-Key", "conflict-http-key")
                        .content("{\"text\":\"Two.\",\"filename\":\"notes.md\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("idempotency_conflict"))
                .andExpect(jsonPath("$.detail").value("Idempotency-Key was already used with a different request."));
        assertThat(jobRowCount()).isEqualTo(1);
    }

    @Test
    void badIdempotencyKeyReturns400AndEnqueuesNothing() throws Exception {
        mockMvc.perform(post("/v1/ingest/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Idempotency-Key", "bad key!")
                        .content("{\"text\":\"Hello.\",\"filename\":\"notes.md\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("validation_error"));
        assertThat(jobRowCount()).isZero();
    }

    @Test
    void invalidMetadataAndUnknownFieldReturn400AndEnqueueNothing() throws Exception {
        mockMvc.perform(post("/v1/ingest/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"Hello.\",\"filename\":\"notes.md\",\"metadata\":{\"k\":42}}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("validation_error"));
        mockMvc.perform(post("/v1/ingest/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"Hello.\",\"filename\":\"notes.md\",\"callback_url\":\"https://example.invalid\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("validation_error"));
        assertThat(jobRowCount()).isZero();
    }

    @Test
    void multipartMagicMismatch422AndUnsupportedExtension415EnqueueNothing() throws Exception {
        MockMultipartFile fakePng = new MockMultipartFile(
                "file", "fake.png", "image/png", "not a png".getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(multipart("/v1/ingest/jobs").file(fakePng))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("unprocessable_entity"));

        MockMultipartFile exe = new MockMultipartFile(
                "file", "evil.exe", "application/octet-stream", "MZ".getBytes(StandardCharsets.UTF_8));
        mockMvc.perform(multipart("/v1/ingest/jobs").file(exe))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value("unsupported_media_type"));
        assertThat(jobRowCount()).isZero();
    }

    @Test
    void oversizeJobsJsonReturns413BeforeController() throws Exception {
        String body = "{\"text\":\"" + "x".repeat(2000) + "\",\"filename\":\"notes.md\"}";
        mockMvc.perform(post("/v1/ingest/jobs")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isPayloadTooLarge())
                .andExpect(jsonPath("$.code").value("payload_too_large"));
        assertThat(jobRowCount()).isZero();
    }

    @Test
    void getReturnsMappedShapeForEachStatus() throws Exception {
        jobService.stop();
        try {
            String queuedId = insertJob("queued");
            String runningId = insertJob("running");
            jobRepository.markRunning("default", runningId, NOW.plusSeconds(1));
            jobRepository.updateStage("default", runningId, "INDEX", NOW.plusSeconds(2));
            String succeededId = insertJob("succeeded");
            jobRepository.markRunning("default", succeededId, NOW.plusSeconds(1));
            jobRepository.updateStage("default", succeededId, "EMBED", NOW.plusSeconds(2));
            jobRepository.markSucceeded("default", succeededId, 4, true, NOW.plusSeconds(3));
            String failedId = insertJob("failed");
            jobRepository.markRunning("default", failedId, NOW.plusSeconds(1));
            jobRepository.markFailed("default", failedId, "validation_error", "Broken input.", NOW.plusSeconds(3));

            JsonNode queued = getJob(queuedId);
            assertThat(queued.path("status").asText()).isEqualTo("queued");
            assertThat(queued.path("stage").isNull()).isTrue();
            assertThat(queued.path("chunks").isNull()).isTrue();
            assertThat(queued.path("created").isNull()).isTrue();
            assertThat(queued.path("error").isNull()).isTrue();
            assertThat(queued.path("created_at").asText()).startsWith("2026-06-01T10:00:00");

            JsonNode running = getJob(runningId);
            assertThat(running.path("status").asText()).isEqualTo("running");
            assertThat(running.path("stage").asText()).isEqualTo("index");

            JsonNode succeeded = getJob(succeededId);
            assertThat(succeeded.path("status").asText()).isEqualTo("succeeded");
            assertThat(succeeded.path("stage").isNull()).isTrue();
            assertThat(succeeded.path("chunks").asInt()).isEqualTo(4);
            assertThat(succeeded.path("created").asBoolean()).isTrue();
            assertThat(succeeded.path("error").isNull()).isTrue();

            JsonNode failed = getJob(failedId);
            assertThat(failed.path("status").asText()).isEqualTo("failed");
            assertThat(failed.path("error").path("code").asText()).isEqualTo("validation_error");
            assertThat(failed.path("error").path("message").asText()).isEqualTo("Broken input.");
            assertThat(failed.path("chunks").isNull()).isTrue();
        } finally {
            jobService.start();
        }
    }

    private String insertJob(String label) {
        String jobId = UUID.randomUUID().toString();
        jobRepository.insert(
                jobId, "default", "key-" + label, "hash-" + label, "doc-" + label,
                label + ".md", "text/markdown", 4L, "{}",
                "data".getBytes(StandardCharsets.UTF_8), NOW);
        return jobId;
    }

    @Test
    void getMalformedJobIdReturns400AndUnknownJobsReturn404() throws Exception {
        for (String malformed : List.of("not-a-uuid", "1-1-1-1-1", "12345", UUID.randomUUID().toString().replace("-", ""))) {
            mockMvc.perform(get("/v1/ingest/jobs/" + malformed))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("validation_error"));
        }
        mockMvc.perform(get("/v1/ingest/jobs/" + UUID.randomUUID()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("not_found"))
                .andExpect(jsonPath("$.detail").value("Ingest job not found."));
    }

    @Test
    void getJobAcceptsUppercaseUuidAndNormalizesToLowercase() throws Exception {
        MvcResult submitted = postJobsJson(
                "{\"text\":\"Case test.\",\"filename\":\"notes.md\",\"doc_id\":\"case-doc\"}", "case-key-1");
        assertThat(submitted.getResponse().getStatus()).isEqualTo(202);
        JsonNode body = MAPPER.readTree(submitted.getResponse().getContentAsString());
        String jobId = body.path("job_id").asText();

        JsonNode fetched = getJob(jobId.toUpperCase(java.util.Locale.ROOT));
        assertThat(fetched.path("job_id").asText()).isEqualTo(jobId.toLowerCase(java.util.Locale.ROOT));
        assertThat(fetched.path("doc_id").asText()).isEqualTo("case-doc");
    }

    @Test
    void syncIngestStillReturns201Then200() throws Exception {
        String body = "{\"text\":\"Sync still works.\",\"filename\":\"notes.md\",\"doc_id\":\"sync-doc\"}";
        mockMvc.perform(post("/v1/ingest").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.doc_id").value("sync-doc"))
                .andExpect(jsonPath("$.created").value(true));
        mockMvc.perform(post("/v1/ingest").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.created").value(false));
    }
}
