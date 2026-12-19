package com.ragv2.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.controller.RequestContextFilter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:structured_logging_test;DB_CLOSE_DELAY=-1",
        "spring.main.banner-mode=off",
        "rag.security.exposure=local"
})
class StructuredLoggingTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SECRET = "sk-log-secret-do-not-log";

    @Autowired
    private MockMvc mockMvc;

    @Test
    void requestCompletionIsEmittedAsSingleLineJsonWithTopLevelRequestId(CapturedOutput output) throws Exception {
        mockMvc.perform(get("/healthz")
                        .queryParam("token", "query-secret-123")
                        .header("X-Request-Id", "req-log-test")
                        .header("Authorization", "Bearer " + SECRET)
                        .header("X-API-Key", SECRET))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", "req-log-test"));

        List<String> lines = output.getOut().lines().filter(line -> !line.isBlank()).toList();
        assertThat(lines).isNotEmpty();

        List<JsonNode> parsedLines = new ArrayList<>();
        for (String line : lines) {
            try {
                parsedLines.add(MAPPER.readTree(line));
            } catch (Exception ex) {
                throw new AssertionError("Expected every gateway stdout log line to be JSON, got: " + line, ex);
            }
        }

        int completionIndex = -1;
        for (int i = 0; i < parsedLines.size(); i++) {
            JsonNode node = parsedLines.get(i);
            if (node.path("message").asText().contains("request completed")
                    && "req-log-test".equals(node.path("request_id").asText())) {
                completionIndex = i;
                break;
            }
        }
        assertThat(completionIndex)
                .as("No completion JSON log with request_id req-log-test in captured stdout")
                .isGreaterThanOrEqualTo(0);
        JsonNode completion = parsedLines.get(completionIndex);
        String rawCompletionLine = lines.get(completionIndex);

        assertThat(completion.path("level").asText()).isEqualTo("INFO");
        String timestamp = completion.hasNonNull("@timestamp")
                ? completion.path("@timestamp").asText()
                : completion.path("timestamp").asText();
        assertThat(timestamp).matches("\\d{4}-\\d{2}-\\d{2}T.*");
        String loggerName = completion.hasNonNull("logger_name")
                ? completion.path("logger_name").asText()
                : completion.path("logger").asText();
        assertThat(loggerName).isEqualTo(RequestContextFilter.class.getName());

        String message = completion.path("message").asText();
        assertThat(message)
                .contains("request completed")
                .contains("method=GET")
                .contains("path=/healthz")
                .contains("status=200")
                .containsPattern("duration_ms=\\d+")
                .doesNotContain("query-secret-123");

        assertThat(rawCompletionLine)
                .contains("\"request_id\":\"req-log-test\"")
                .doesNotContain(SECRET)
                .doesNotContain("Bearer")
                .doesNotContain("query-secret-123");
        assertThat(output.getOut())
                .doesNotContain(SECRET)
                .doesNotContain("Bearer")
                .doesNotContain("query-secret-123");
    }
}
