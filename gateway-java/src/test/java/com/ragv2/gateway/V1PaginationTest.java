package com.ragv2.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import com.ragv2.gateway.service.DocumentCursor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:v1_pagination_test;DB_CLOSE_DELAY=-1",
        "rag.security.exposure=public",
        "rag.metrics.token=test-metrics-token-123",
        "rag.security.auth-mode=auto",
        "rag.limits.rate-limit-query-per-minute=10000",
        "rag.limits.rate-limit-ingest-per-minute=10000",
        "rag.limits.rate-limit-auth-failures-per-minute=10000",
        "rag.api-keys.json=["
                + "{\"name\":\"read-a\",\"key\":\"read-a-0123456789abcdef0123456789abcdef\",\"tenant\":\"tenant-a\",\"roles\":[\"read\"]},"
                + "{\"name\":\"read-b\",\"key\":\"read-b-0123456789abcdef0123456789abcdef\",\"tenant\":\"tenant-b\",\"roles\":[\"read\"]}"
                + "]"
})
class V1PaginationTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String READ_A = "read-a-0123456789abcdef0123456789abcdef";
    private static final String READ_B = "read-b-0123456789abcdef0123456789abcdef";
    private static final Pattern LINK_PATTERN =
            Pattern.compile("^</v1/documents\\?limit=(\\d+)&cursor=([A-Za-z0-9_-]+)>; rel=\"next\"$");

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private AiPythonClient aiPythonClient;

    @MockitoBean
    private EngineRustClient engineRustClient;

    private void insertDoc(String tenantId, String docId, String createdAt, String metadataJson) {
        jdbcTemplate.update(
                "INSERT INTO documents (tenant_id, doc_id, filename, content_type, size_bytes, status, "
                        + "chunk_count, error_message, created_at, metadata_json) "
                        + "VALUES (?, ?, ?, 'text/markdown', 10, 'READY', 1, NULL, ?, ?)",
                tenantId,
                docId,
                docId + ".md",
                Timestamp.from(Instant.parse(createdAt)),
                metadataJson
        );
    }

    @BeforeEach
    void setUp() {
        jdbcTemplate.update("DELETE FROM documents");
        insertDoc("tenant-a", "d1", "2026-01-01T00:00:00Z", "{}");
        insertDoc("tenant-a", "d2", "2026-02-01T00:00:00Z", "{}");
        insertDoc("tenant-a", "d3", "2026-02-01T00:00:00Z", "{}");
        insertDoc("tenant-a", "d4", "2026-03-01T00:00:00Z", "{}");
        insertDoc("tenant-a", "d5", "2026-04-01T00:00:00Z", "{\"source\":\"page\"}");
        insertDoc("tenant-b", "b1", "2026-05-01T00:00:00Z", "{}");
        insertDoc("tenant-b", "b2", "2026-06-01T00:00:00Z", "{}");
    }

    private MockHttpServletResponse getOk(String uri, String key) throws Exception {
        return mockMvc.perform(get(uri).header("Authorization", "Bearer " + key))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andReturn()
                .getResponse();
    }

    private static JsonNode json(MockHttpServletResponse response) throws Exception {
        return MAPPER.readTree(response.getContentAsString());
    }

    private static List<String> ids(JsonNode array) {
        List<String> ids = new ArrayList<>();
        array.forEach(node -> ids.add(node.path("doc_id").asText()));
        return ids;
    }

    private static String extractCursor(String link) {
        assertThat(link).isNotNull().matches(LINK_PATTERN);
        Matcher matcher = LINK_PATTERN.matcher(link);
        assertThat(matcher.matches()).isTrue();
        return matcher.group(2);
    }

    @Test
    void noParamsReturnsFullListWithTotalCountAndLinkAbsent() throws Exception {
        MockHttpServletResponse response = getOk("/v1/documents", READ_A);
        assertThat(response.getHeader("X-Total-Count")).isEqualTo("5");
        assertThat(response.getHeader("Link")).isNull();
        JsonNode body = json(response);
        assertThat(body.isArray()).isTrue();
        assertThat(ids(body)).containsExactly("d5", "d4", "d3", "d2", "d1");
        assertThat(body.get(0).path("metadata").path("source").asText()).isEqualTo("page");
        assertThat(body.get(1).path("metadata").isObject()).isTrue();
        assertThat(body.get(1).path("metadata").isEmpty()).isTrue();
    }

    @Test
    void limitPaginationFollowsLinkUntilLastPageWithNoDuplicatesOrSkips() throws Exception {
        String nextUri = "/v1/documents?limit=2";
        List<String> collected = new ArrayList<>();
        int pages = 0;
        while (nextUri != null) {
            MockHttpServletResponse response = getOk(nextUri, READ_A);
            assertThat(response.getHeader("X-Total-Count")).isEqualTo("5");
            JsonNode body = json(response);
            assertThat(body.isArray()).isTrue();
            List<String> pageIds = ids(body);
            assertThat(pageIds).hasSizeLessThanOrEqualTo(2);
            collected.addAll(pageIds);

            String link = response.getHeader("Link");
            if (link == null) {
                nextUri = null;
            } else {
                assertThat(link).matches(LINK_PATTERN);
                String cursor = extractCursor(link);
                assertThat(cursor).matches("[A-Za-z0-9_-]+");
                nextUri = "/v1/documents?limit=2&cursor=" + cursor;
            }
            pages++;
            assertThat(pages).isLessThanOrEqualTo(4);
        }
        assertThat(pages).isEqualTo(3);
        assertThat(collected).containsExactly("d5", "d4", "d3", "d2", "d1");
    }

    @Test
    void limitValidationCursorRequiresLimitAndInvalidCursorReturn400() throws Exception {
        for (String limit : List.of("0", "-1", "201")) {
            mockMvc.perform(get("/v1/documents?limit=" + limit).header("Authorization", "Bearer " + READ_A))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("validation_error"))
                    .andExpect(jsonPath("$.detail").value("limit must be between 1 and 200."));
        }
        mockMvc.perform(get("/v1/documents?limit=abc").header("Authorization", "Bearer " + READ_A))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("validation_error"));

        String validCursor = DocumentCursor.encode(Instant.parse("2026-03-01T00:00:00Z"), "d4");
        mockMvc.perform(get("/v1/documents?cursor=" + validCursor).header("Authorization", "Bearer " + READ_A))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("validation_error"))
                .andExpect(jsonPath("$.detail").value("cursor requires limit."));

        for (String badCursor : List.of("not-base64!!", "", "aW52YWxpZA")) {
            mockMvc.perform(get("/v1/documents?limit=2&cursor=" + badCursor)
                            .header("Authorization", "Bearer " + READ_A))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("validation_error"))
                    .andExpect(jsonPath("$.detail").value("Invalid pagination cursor."));
        }

        MockHttpServletResponse maxLimit = getOk("/v1/documents?limit=200", READ_A);
        assertThat(maxLimit.getHeader("X-Total-Count")).isEqualTo("5");
        assertThat(maxLimit.getHeader("Link")).isNull();
        assertThat(ids(json(maxLimit))).containsExactly("d5", "d4", "d3", "d2", "d1");

        MockHttpServletResponse minLimit = getOk("/v1/documents?limit=1", READ_A);
        assertThat(ids(json(minLimit))).containsExactly("d5");
        assertThat(minLimit.getHeader("Link")).matches(LINK_PATTERN);

        String pastEndCursor = DocumentCursor.encode(Instant.parse("2026-01-01T00:00:00Z"), "d1");
        MockHttpServletResponse emptyPage = getOk("/v1/documents?limit=2&cursor=" + pastEndCursor, READ_A);
        assertThat(emptyPage.getHeader("X-Total-Count")).isEqualTo("5");
        assertThat(emptyPage.getHeader("Link")).isNull();
        JsonNode emptyBody = json(emptyPage);
        assertThat(emptyBody.isArray()).isTrue();
        assertThat(emptyBody).isEmpty();
    }

    @Test
    void tenantScopedPaginationAndTotalCountsNeverLeakAcrossTenants() throws Exception {
        MockHttpServletResponse fullB = getOk("/v1/documents", READ_B);
        assertThat(fullB.getHeader("X-Total-Count")).isEqualTo("2");
        assertThat(fullB.getHeader("Link")).isNull();
        assertThat(ids(json(fullB))).containsExactly("b2", "b1");

        MockHttpServletResponse pageB1 = getOk("/v1/documents?limit=1", READ_B);
        assertThat(pageB1.getHeader("X-Total-Count")).isEqualTo("2");
        assertThat(ids(json(pageB1))).containsExactly("b2");
        String cursorB = extractCursor(pageB1.getHeader("Link"));

        MockHttpServletResponse pageB2 = getOk("/v1/documents?limit=1&cursor=" + cursorB, READ_B);
        assertThat(pageB2.getHeader("X-Total-Count")).isEqualTo("2");
        assertThat(pageB2.getHeader("Link")).isNull();
        assertThat(ids(json(pageB2))).containsExactly("b1");

        // A cursor produced for tenant-b used by tenant-a still only returns tenant-a data.
        MockHttpServletResponse crossA = getOk("/v1/documents?limit=2&cursor=" + cursorB, READ_A);
        assertThat(crossA.getHeader("X-Total-Count")).isEqualTo("5");
        assertThat(ids(json(crossA))).allMatch(id -> id.startsWith("d"));

        // A cursor containing a tenant-a doc id used by tenant-b still only returns tenant-b data.
        String foreignDocIdCursor = DocumentCursor.encode(Instant.parse("2026-07-01T00:00:00Z"), "d5");
        MockHttpServletResponse crossB = getOk("/v1/documents?limit=10&cursor=" + foreignDocIdCursor, READ_B);
        assertThat(crossB.getHeader("X-Total-Count")).isEqualTo("2");
        assertThat(ids(json(crossB))).containsExactly("b2", "b1");
    }

    @Test
    void outOfRangeYearCursorsReturn400AndBoundaryYearsBindSafely() throws Exception {
        List<String> outOfRangeCursors = List.of(
                DocumentCursor.encode(Instant.parse("+1000000000-01-01T00:00:00Z"), "doc"),
                DocumentCursor.encode(Instant.parse("+10000-01-01T00:00:00Z"), "doc"),
                DocumentCursor.encode(Instant.parse("-0001-01-01T00:00:00Z"), "doc"),
                DocumentCursor.encode(Instant.parse("-1000000000-01-01T00:00:00Z"), "doc")
        );
        for (String cursor : outOfRangeCursors) {
            mockMvc.perform(get("/v1/documents?limit=2&cursor=" + cursor)
                            .header("Authorization", "Bearer " + READ_A))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("validation_error"))
                    .andExpect(jsonPath("$.detail").value("Invalid pagination cursor."));
        }

        String maxYearCursor = DocumentCursor.encode(
                Instant.parse("9999-12-31T23:59:59.999999999Z"), "doc"
        );
        MockHttpServletResponse maxPage = getOk(
                "/v1/documents?limit=2&cursor=" + maxYearCursor, READ_A
        );
        assertThat(maxPage.getHeader("X-Total-Count")).isEqualTo("5");
        assertThat(ids(json(maxPage))).containsExactly("d5", "d4");
        assertThat(maxPage.getHeader("Link")).matches(LINK_PATTERN);

        String minYearCursor = DocumentCursor.encode(Instant.parse("0000-01-01T00:00:00Z"), "doc");
        MockHttpServletResponse minPage = getOk(
                "/v1/documents?limit=2&cursor=" + minYearCursor, READ_A
        );
        assertThat(minPage.getHeader("X-Total-Count")).isEqualTo("5");
        assertThat(minPage.getHeader("Link")).isNull();
        assertThat(json(minPage)).isEmpty();
    }

    @Test
    void legacyApiDocumentsRemainsUnpaginatedFullList() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/documents?limit=1")
                        .header("Authorization", "Bearer " + READ_A))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(5))
                .andReturn();
        assertThat(result.getResponse().getHeader("Link")).isNull();
        assertThat(result.getResponse().getHeader("X-Total-Count")).isNull();
        JsonNode body = MAPPER.readTree(result.getResponse().getContentAsString());
        assertThat(ids(body)).containsExactly("d5", "d4", "d3", "d2", "d1");
        assertThat(body.get(0).path("status").asText()).isEqualTo("READY");
        assertThat(body.get(0).path("metadata").path("source").asText()).isEqualTo("page");
    }
}
