package com.ragv2.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.model.Dtos;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:v1_validation_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=local",
        "rag.limits.rate-limit-query-per-minute=10000",
        "rag.limits.rate-limit-ingest-per-minute=10000",
        "rag.limits.rate-limit-auth-failures-per-minute=10000"
})
class V1ValidationTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private Environment environment;

    @MockitoBean
    private AiPythonClient aiPythonClient;

    @MockitoBean
    private EngineRustClient engineRustClient;

    @BeforeEach
    void setUp() {
        jdbcTemplate.update("DELETE FROM documents");
        lenient().when(aiPythonClient.parse(anyString(), any(byte[].class)))
                .thenAnswer(invocation -> new Dtos.ParseResponse(invocation.getArgument(0), "parsed content", 14, null));
        lenient().when(engineRustClient.chunk(any())).thenAnswer(invocation -> {
            Dtos.ChunkRequest request = invocation.getArgument(0);
            List<Dtos.ChunkItem> items = List.of(new Dtos.ChunkItem(
                    request.docId() + "#chunk-0",
                    0,
                    request.text(),
                    0,
                    request.text().length()
            ));
            return new Dtos.ChunkResponse(items);
        });
        lenient().when(aiPythonClient.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            List<List<Double>> vectors = texts.stream().map(ignored -> List.of(1.0, 0.0)).toList();
            return new Dtos.EmbedResponse(vectors, "fake-embed", 2);
        });
        lenient().when(engineRustClient.index(any())).thenAnswer(invocation -> {
            Dtos.IndexRequest request = invocation.getArgument(0);
            return new Dtos.IndexResponse(
                    request.docId(),
                    request.chunks().size(),
                    request.chunks().size(),
                    request.dim()
            );
        });
        lenient().when(engineRustClient.deleteDocument(anyString(), anyString()))
                .thenAnswer(invocation -> new Dtos.DeleteIndexResponse(invocation.getArgument(1), 1));
        lenient().when(engineRustClient.search(any()))
                .thenReturn(new Dtos.SearchResponse(List.of()));
    }

    private MvcResult postJson(String path, String body) throws Exception {
        return mockMvc.perform(post(path)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
    }

    private static String json(Object value) throws Exception {
        return MAPPER.writeValueAsString(value);
    }

    private void assertProblem(MvcResult result, int expectedStatus, String expectedCode) throws Exception {
        MockHttpServletResponse response = result.getResponse();
        assertThat(response.getStatus()).isEqualTo(expectedStatus);
        assertThat(response.getContentType()).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        JsonNode node = MAPPER.readTree(response.getContentAsString());
        assertThat(node.path("type").asText()).startsWith("https://ragv2.local/problems/");
        assertThat(node.path("title").asText()).isNotBlank();
        assertThat(node.path("status").asInt()).isEqualTo(expectedStatus);
        assertThat(node.path("detail").asText()).isNotBlank();
        assertThat(node.path("code").asText()).isEqualTo(expectedCode);
        assertThat(node.path("request_id").asText()).isNotBlank();
        assertThat(node.path("instance").asText()).startsWith("/v1/");
        assertThat(response.getHeader("X-Request-Id")).isEqualTo(node.path("request_id").asText());
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(response.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(response.getHeader("Referrer-Policy")).isEqualTo("no-referrer");
        assertThat(response.getContentAsString()).doesNotContain("Exception").doesNotContain("at com.ragv2");
    }

    @Test
    void ingestJsonRejectsUnknownFieldsAndInvalidShapes() throws Exception {
        List<String> bodies = List.of(
                "{\"text\":\"ok\",\"url\":\"http://evil.example\"}",
                "{\"text\":\"ok\",\"callback_url\":\"http://evil.example\"}",
                "{\"text\":\"ok\",\"foo\":1}",
                "{}",
                "{\"text\":null}",
                "{\"text\":123}",
                "{\"text\":\"\"}",
                "{\"text\":\"   \\n\\t\"}",
                "{\"text\":\"ok\",\"filename\":123}",
                "{\"text\":\"ok\",\"doc_id\":123}",
                "{broken",
                "[]",
                "null"
        );
        for (String body : bodies) {
            assertProblem(postJson("/v1/ingest", body), 400, "validation_error");
        }
        MvcResult emptyBody = mockMvc.perform(post("/v1/ingest").contentType(MediaType.APPLICATION_JSON))
                .andReturn();
        assertProblem(emptyBody, 400, "validation_error");

        MvcResult unknownUrl = mockMvc.perform(post("/v1/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Request-Id", "req-val-1")
                        .content("{\"text\":\"ok\",\"url\":\"http://evil.example\"}"))
                .andReturn();
        assertProblem(unknownUrl, 400, "validation_error");
        JsonNode problem = MAPPER.readTree(unknownUrl.getResponse().getContentAsString());
        assertThat(problem.path("type").asText()).isEqualTo("https://ragv2.local/problems/validation-error");
        assertThat(problem.path("title").asText()).isEqualTo("Bad Request");
        assertThat(problem.path("request_id").asText()).isEqualTo("req-val-1");
        assertThat(problem.path("instance").asText()).isEqualTo("/v1/ingest");
        assertThat(unknownUrl.getResponse().getContentAsString()).doesNotContain("http://evil.example");

        verifyNoInteractions(aiPythonClient, engineRustClient);
    }

    @Test
    void ingestJsonValidatesFilenameRules() throws Exception {
        List<String> invalidFilenames = List.of(
                "",
                "../notes.md",
                "dir/notes.md",
                "dir\\notes.md",
                "notes.md\u0000",
                "notes.pdf",
                "notes",
                ".md",
                "a".repeat(253) + ".md"
        );
        for (String filename : invalidFilenames) {
            String body = json(Map.of("text", "ok", "filename", filename));
            assertProblem(postJson("/v1/ingest", body), 400, "validation_error");
        }
        verifyNoInteractions(aiPythonClient, engineRustClient);

        MvcResult accepted = postJson(
                "/v1/ingest",
                "{\"text\":\"content\",\"filename\":\"custom.txt\",\"doc_id\":\"custom-file-1\"}"
        );
        assertThat(accepted.getResponse().getStatus()).isEqualTo(201);
        JsonNode body = MAPPER.readTree(accepted.getResponse().getContentAsString());
        assertThat(body.path("filename").asText()).isEqualTo("custom.txt");
        assertThat(body.path("doc_id").asText()).isEqualTo("custom-file-1");
        assertThat(body.path("status").asText()).isEqualTo("ready");

        mockMvc.perform(get("/v1/documents/custom-file-1"))
                .andExpect(status().isOk())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                        .jsonPath("$.content_type").value("text/plain"));
    }

    @Test
    void ingestJsonRejectsNulText() throws Exception {
        MvcResult result = postJson("/v1/ingest", "{\"text\":\"abc\\u0000def\"}");
        assertProblem(result, 422, "unprocessable_entity");
        JsonNode body = MAPPER.readTree(result.getResponse().getContentAsString());
        assertThat(body.path("detail").asText().toLowerCase()).contains("nul");
        verifyNoInteractions(aiPythonClient, engineRustClient);
    }

    @Test
    void ingestJsonRejectsChunkCapBeforeEmbedding() throws Exception {
        List<Dtos.ChunkItem> chunks = new ArrayList<>();
        for (int i = 0; i < 1001; i++) {
            chunks.add(new Dtos.ChunkItem("big#chunk-" + i, i, "chunk " + i, 0, 7));
        }
        doReturn(new Dtos.ChunkResponse(chunks)).when(engineRustClient).chunk(any());

        MvcResult result = postJson("/v1/ingest", "{\"text\":\"large text\",\"doc_id\":\"big-doc\"}");
        assertProblem(result, 413, "payload_too_large");
        JsonNode body = MAPPER.readTree(result.getResponse().getContentAsString());
        assertThat(body.path("detail").asText().toLowerCase()).contains("chunk");
        verify(aiPythonClient, never()).embed(anyList());
        verify(engineRustClient, never()).index(any());
    }

    @Test
    void limitsRejectOversizedTextFileAndRawJsonWith413() throws Exception {
        int fileLimit = 20 * 1024 * 1024;
        int jsonLimit = 21 * 1024 * 1024;

        byte[] prefix = "{\"text\":\"".getBytes(StandardCharsets.UTF_8);
        byte[] textBody = new byte[prefix.length + fileLimit + 1 + 2];
        System.arraycopy(prefix, 0, textBody, 0, prefix.length);
        Arrays.fill(textBody, prefix.length, prefix.length + fileLimit + 1, (byte) 'a');
        textBody[textBody.length - 2] = '"';
        textBody[textBody.length - 1] = '}';
        assertThat(textBody.length).isLessThanOrEqualTo(jsonLimit);

        MvcResult bigText = mockMvc.perform(post("/v1/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Request-Id", "req-big-text")
                        .content(textBody))
                .andReturn();
        assertProblem(bigText, 413, "payload_too_large");
        assertThat(bigText.getResponse().getHeader("X-Request-Id")).isEqualTo("req-big-text");
        verifyNoInteractions(aiPythonClient, engineRustClient);

        byte[] bigJson = new byte[jsonLimit + 1];
        Arrays.fill(bigJson, (byte) 'a');
        MvcResult rawTooBig = mockMvc.perform(post("/v1/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Request-Id", "req-big-json")
                        .content(bigJson))
                .andReturn();
        assertProblem(rawTooBig, 413, "payload_too_large");
        verifyNoInteractions(aiPythonClient, engineRustClient);

        byte[] bigFile = new byte[fileLimit + 1];
        Arrays.fill(bigFile, (byte) 'a');
        MockMultipartFile file = new MockMultipartFile("file", "big.md", "text/markdown", bigFile);
        MvcResult bigUpload = mockMvc.perform(multipart("/v1/ingest")
                        .file(file)
                        .header("X-Request-Id", "req-big-file"))
                .andReturn();
        assertProblem(bigUpload, 413, "payload_too_large");
        verifyNoInteractions(aiPythonClient, engineRustClient);

        MockMultipartFile smallFile = new MockMultipartFile(
                "file", "small.md", "text/markdown", "ok".getBytes(StandardCharsets.UTF_8)
        );
        MvcResult requestTooBig = mockMvc.perform(multipart("/v1/ingest")
                        .file(smallFile)
                        .header("Content-Length", String.valueOf(25L * 1024 * 1024 + 1)))
                .andReturn();
        assertProblem(requestTooBig, 413, "payload_too_large");
        verifyNoInteractions(aiPythonClient, engineRustClient);

        assertThat(environment.getProperty("spring.servlet.multipart.max-file-size")).isEqualTo("20MB");
        assertThat(environment.getProperty("spring.servlet.multipart.max-request-size")).isEqualTo("25MB");
    }

    @Test
    void ingestJsonValidatesDocIdRule() throws Exception {
        List<String> invalidIds = List.of(
                "",
                ".",
                "..",
                "a/b",
                "a\\b",
                "has space",
                "café",
                "doc\u0000id",
                "a".repeat(65)
        );
        for (String docId : invalidIds) {
            String body = json(Map.of("text", "ok", "doc_id", docId));
            assertProblem(postJson("/v1/ingest", body), 400, "validation_error");
        }
        verifyNoInteractions(aiPythonClient, engineRustClient);
    }

    @Test
    void ingestMultipartValidatesFilenameExtensionFileAndExtraFields() throws Exception {
        byte[] markdown = "content".getBytes(StandardCharsets.UTF_8);

        MockMultipartFile exe = new MockMultipartFile(
                "file", "evil.exe", "application/octet-stream", "MZ fake binary".getBytes(StandardCharsets.UTF_8)
        );
        assertProblem(
                mockMvc.perform(multipart("/v1/ingest").file(exe)).andReturn(),
                415,
                "unsupported_media_type"
        );

        List<String> invalidFilenames = List.of(
                "../evil.md",
                "dir\\evil.md",
                "bad\u0000.md",
                "a".repeat(253) + ".md",
                ""
        );
        for (String filename : invalidFilenames) {
            MockMultipartFile file = new MockMultipartFile("file", filename, "text/markdown", markdown);
            assertProblem(
                    mockMvc.perform(multipart("/v1/ingest").file(file)).andReturn(),
                    400,
                    "validation_error"
            );
        }

        assertProblem(
                mockMvc.perform(multipart("/v1/ingest").param("doc_id", "missing-file")).andReturn(),
                400,
                "validation_error"
        );

        MockMultipartFile empty = new MockMultipartFile("file", "empty.md", "text/markdown", new byte[0]);
        assertProblem(
                mockMvc.perform(multipart("/v1/ingest").file(empty)).andReturn(),
                400,
                "validation_error"
        );

        MockMultipartFile valid = new MockMultipartFile("file", "valid.md", "text/markdown", markdown);
        assertProblem(
                mockMvc.perform(multipart("/v1/ingest").file(valid).param("url", "http://evil.example")).andReturn(),
                400,
                "validation_error"
        );
        assertProblem(
                mockMvc.perform(multipart("/v1/ingest").file(valid)
                        .param("callback_url", "http://evil.example")).andReturn(),
                400,
                "validation_error"
        );
        MockMultipartFile extraFile = new MockMultipartFile(
                "callback_url", null, "text/plain", "http://evil.example".getBytes(StandardCharsets.UTF_8)
        );
        assertProblem(
                mockMvc.perform(multipart("/v1/ingest").file(valid).file(extraFile)).andReturn(),
                400,
                "validation_error"
        );
        assertProblem(
                mockMvc.perform(multipart("/v1/ingest").file(valid).param("doc_id", "..")).andReturn(),
                400,
                "validation_error"
        );

        verifyNoInteractions(aiPythonClient, engineRustClient);
    }

    @Test
    void ingestMultipartValidatesMagicBytesNulAndUtf8() throws Exception {
        List<MockMultipartFile> invalidFiles = List.of(
                new MockMultipartFile("file", "fake.pdf", "application/pdf", "MZ fake pdf".getBytes(StandardCharsets.UTF_8)),
                new MockMultipartFile("file", "fake.png", "image/png", "not a png".getBytes(StandardCharsets.UTF_8)),
                new MockMultipartFile("file", "fake.jpg", "image/jpeg", "not a jpeg".getBytes(StandardCharsets.UTF_8)),
                new MockMultipartFile("file", "fake.jpeg", "image/jpeg", new byte[]{1, 2, 3, 4}),
                new MockMultipartFile("file", "fake.webp", "image/webp", "RIFFxxxxNOPE".getBytes(StandardCharsets.UTF_8)),
                new MockMultipartFile("file", "nul.md", "text/markdown", new byte[]{'a', 'b', 'c', 0, 'd'}),
                new MockMultipartFile("file", "invalid.txt", "text/plain", new byte[]{(byte) 0xC3, 0x28})
        );
        for (MockMultipartFile file : invalidFiles) {
            MvcResult result = mockMvc.perform(multipart("/v1/ingest").file(file)).andReturn();
            assertProblem(result, 422, "unprocessable_entity");
            String body = result.getResponse().getContentAsString();
            assertThat(body)
                    .doesNotContain("fake.pdf")
                    .doesNotContain("MZ")
                    .doesNotContain("not a png")
                    .doesNotContain("http://")
                    .doesNotContain("Stack");
        }
        verifyNoInteractions(aiPythonClient, engineRustClient);

        record ValidUpload(String docId, String filename, String contentType, byte[] bytes) {}
        List<ValidUpload> validUploads = List.of(
                new ValidUpload("pdf-ok", "doc.pdf", "application/pdf", "%PDF-1.7\n".getBytes(StandardCharsets.UTF_8)),
                new ValidUpload("png-ok", "img.png", "image/png",
                        new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A}),
                new ValidUpload("jpg-ok", "img.jpg", "image/jpeg",
                        new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0}),
                new ValidUpload("jpeg-ok", "img.jpeg", "image/jpeg",
                        new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE1}),
                new ValidUpload("webp-ok", "img.webp", "image/webp",
                        new byte[]{'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'E', 'B', 'P'})
        );
        for (ValidUpload upload : validUploads) {
            MockMultipartFile file = new MockMultipartFile(
                    "file", upload.filename(), upload.contentType(), upload.bytes()
            );
            mockMvc.perform(multipart("/v1/ingest").file(file).param("doc_id", upload.docId()))
                    .andExpect(status().isCreated())
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                            .jsonPath("$.doc_id").value(upload.docId()))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers
                            .jsonPath("$.status").value("ready"));
        }
    }

    @Test
    void queryValidationRejectsUnknownFieldsAndBadInputs() throws Exception {
        List<String> badQueryBodies = List.of(
                "{\"question\":\"hi\",\"url\":\"http://evil.example\"}",
                "{\"question\":\"hi\",\"callback_url\":\"http://evil.example\"}",
                "{\"question\":\"hi\",\"foo\":1}",
                "{}",
                "{\"question\":null}",
                "{\"question\":123}",
                "{\"question\":\"\"}",
                "{\"question\":\"   \\n\\t\"}",
                json(Map.of("question", "a".repeat(4001))),
                "{\"question\":\"hi\",\"mode\":\"semantic\"}",
                "{\"question\":\"hi\",\"mode\":5}",
                "{\"question\":\"hi\",\"top_k\":\"5\"}",
                "{\"question\":\"hi\",\"top_k\":1.5}",
                "{\"question\":\"hi\",\"top_k\":true}",
                "{\"question\":\"hi\",\"top_k\":{}}",
                "{\"question\":\"hi\",\"top_k\":[]}",
                "{\"question\":\"hi\",\"doc_ids\":\"doc-1\"}",
                json(Map.of("question", "hi", "doc_ids", Collections.nCopies(101, "d"))),
                json(Map.of("question", "hi", "doc_ids", List.of("a".repeat(65)))),
                json(Map.of("question", "hi", "doc_ids", List.of(123))),
                json(Map.of("question", "hi", "doc_ids", Collections.singletonList(null))),
                json(Map.of("question", "hi", "doc_ids", List.of(""))),
                "{\"question\":\"hi\",\"metadata_filters\":[]}",
                "{\"question\":\"hi\",\"metadata_filters\":{\"k\":1}}",
                "{\"question\":\"hi\",\"metadata_filters\":{\"bad key\":\"v\"}}",
                "{\"question\":\"hi\",\"vector_weight\":-0.1}",
                "{\"question\":\"hi\",\"bm25_weight\":\"1\"}",
                "{\"question\":\"hi\",\"vector_weight\":0,\"bm25_weight\":0}",
                "{\"question\":\"hi\",\"rerank\":\"bogus\"}",
                "{\"question\":\"hi\",\"rerank_lambda\":0.5}",
                "{\"question\":\"hi\",\"mode\":\"bm25\",\"rerank\":\"mmr\"}",
                "{\"question\":\"hi\",\"rerank\":\"mmr\",\"rerank_lambda\":1.5}",
                "{broken",
                "[]"
        );
        for (String body : badQueryBodies) {
            assertProblem(postJson("/v1/query", body), 400, "validation_error");
        }
        verifyNoInteractions(aiPythonClient, engineRustClient);

        List<String> hundredIds = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            hundredIds.add("doc-" + i);
        }
        MvcResult maxBoundary = postJson(
                "/v1/query",
                json(Map.of("question", "a".repeat(4000), "mode", "bm25", "doc_ids", hundredIds))
        );
        assertThat(maxBoundary.getResponse().getStatus()).isEqualTo(200);
        verify(aiPythonClient, never()).embed(anyList());
        verify(engineRustClient).search(any());
    }

    @Test
    void wrongContentTypesMalformedBodiesAndOversizedQueryBody() throws Exception {
        assertProblem(
                mockMvc.perform(post("/v1/query")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("{\"question\":\"hi\"}")).andReturn(),
                415,
                "unsupported_media_type"
        );
        assertProblem(
                mockMvc.perform(post("/v1/ingest")
                        .contentType(MediaType.TEXT_PLAIN)
                        .content("plain text")).andReturn(),
                415,
                "unsupported_media_type"
        );
        assertProblem(
                mockMvc.perform(post("/v1/query").content("{\"question\":\"hi\"}")).andReturn(),
                415,
                "unsupported_media_type"
        );
        assertProblem(postJson("/v1/query", "{broken"), 400, "validation_error");
        assertProblem(postJson("/v1/query", "[]"), 400, "validation_error");
        assertProblem(
                mockMvc.perform(post("/v1/query").contentType(MediaType.APPLICATION_JSON)).andReturn(),
                400,
                "validation_error"
        );
        verifyNoInteractions(aiPythonClient, engineRustClient);

        byte[] prefix = "{\"question\":\"".getBytes(StandardCharsets.UTF_8);
        byte[] oversized = new byte[70_000];
        System.arraycopy(prefix, 0, oversized, 0, prefix.length);
        Arrays.fill(oversized, prefix.length, oversized.length - 2, (byte) 'a');
        oversized[oversized.length - 2] = '"';
        oversized[oversized.length - 1] = '}';
        MvcResult tooLarge = mockMvc.perform(post("/v1/query")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Request-Id", "req-big-query")
                        .content(oversized))
                .andReturn();
        assertProblem(tooLarge, 413, "payload_too_large");
        assertThat(tooLarge.getResponse().getHeader("X-Request-Id")).isEqualTo("req-big-query");
        verifyNoInteractions(aiPythonClient, engineRustClient);
    }

    @Test
    void pathDocIdValidationAndRoutingErrorsReturnProblemDetails() throws Exception {
        List<String> invalidIds = List.of(
                ".",
                "..",
                "bad id",
                "café",
                "a".repeat(65)
        );
        for (String docId : invalidIds) {
            assertProblem(
                    mockMvc.perform(get("/v1/documents/{docId}", docId)).andReturn(),
                    400,
                    "validation_error"
            );
            assertProblem(
                    mockMvc.perform(delete("/v1/documents/{docId}", docId)).andReturn(),
                    400,
                    "validation_error"
            );
        }

        assertProblem(mockMvc.perform(get("/v1/nope")).andReturn(), 404, "not_found");

        mockMvc.perform(get("/v1/ingest").header("X-Request-Id", "req-405"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(header().string("X-Request-Id", "req-405"))
                .andExpect(header().exists("Allow"))
                .andExpect(header().string("Allow", org.hamcrest.Matchers.containsString("POST")));
        assertProblem(mockMvc.perform(get("/v1/ingest")).andReturn(), 405, "method_not_allowed");

        MvcResult wrongDelete = mockMvc.perform(delete("/v1/query")).andReturn();
        assertProblem(wrongDelete, 405, "method_not_allowed");
        assertThat(wrongDelete.getResponse().getHeader("Allow")).contains("POST");

        assertProblem(mockMvc.perform(post("/v1/health").contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn(),
                405, "method_not_allowed");
        assertProblem(mockMvc.perform(put("/v1/documents/abc").contentType(MediaType.APPLICATION_JSON).content("{}")).andReturn(),
                405, "method_not_allowed");
    }

    @Test
    void parseQueryJsonAcceptsOptionalBooleanStream() throws Exception {
        com.ragv2.gateway.config.LimitsProperties limits =
                new com.ragv2.gateway.config.LimitsProperties(4000, 65536, 22020096, 100, 1, 60, 10, 30);
        assertThat(com.ragv2.gateway.controller.V1Validation
                .parseQueryJson(MAPPER.readTree("{\"question\":\"q\"}"), limits).stream()).isFalse();
        assertThat(com.ragv2.gateway.controller.V1Validation
                .parseQueryJson(MAPPER.readTree("{\"question\":\"q\",\"stream\":null}"), limits).stream()).isFalse();
        assertThat(com.ragv2.gateway.controller.V1Validation
                .parseQueryJson(MAPPER.readTree("{\"question\":\"q\",\"stream\":true}"), limits).stream()).isTrue();
        assertThat(com.ragv2.gateway.controller.V1Validation
                .parseQueryJson(MAPPER.readTree("{\"question\":\"q\",\"stream\":false}"), limits).stream()).isFalse();
        for (String body : List.of(
                "{\"question\":\"q\",\"stream\":\"true\"}",
                "{\"question\":\"q\",\"stream\":1}",
                "{\"question\":\"q\",\"stream\":[]}",
                "{\"question\":\"q\",\"stream\":{}}"
        )) {
            assertThatThrownBy(() -> com.ragv2.gateway.controller.V1Validation
                    .parseQueryJson(MAPPER.readTree(body), limits))
                    .as("body=%s", body)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Field 'stream' must be a boolean.");
        }
    }

    @Test
    void validateJobIdAcceptsOnlyCanonicalUuids() {
        String valid = "550e8400-e29b-41d4-a716-446655440000";
        assertThat(com.ragv2.gateway.controller.V1Validation.validateJobId(valid)).isEqualTo(valid);
        // Uppercase hex is accepted and normalized to lowercase for lookup.
        assertThat(com.ragv2.gateway.controller.V1Validation.validateJobId(valid.toUpperCase()))
                .isEqualTo(valid.toLowerCase());

        List<String> invalid = List.of(
                "",
                "not-a-uuid",
                "1-1-1-1-1",
                "550e8400e29b41d4a716446655440000",
                "550e8400-e29b-41d4-a716-44665544",
                "550e8400-e29b-41d4-a716-4466554400000",
                "550e8400-e29b-41d4-a716-44665544000g",
                "{550e8400-e29b-41d4-a716-446655440000}",
                " 550e8400-e29b-41d4-a716-446655440000"
        );
        for (String jobId : invalid) {
            assertThatThrownBy(() -> com.ragv2.gateway.controller.V1Validation.validateJobId(jobId))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Invalid job id. Use a canonical UUID.");
        }
        assertThatThrownBy(() -> com.ragv2.gateway.controller.V1Validation.validateJobId(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid job id. Use a canonical UUID.");
    }
}
