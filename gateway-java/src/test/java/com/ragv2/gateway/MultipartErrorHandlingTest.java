package com.ragv2.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.client.EngineRustClient;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:multipart_errors_test;DB_CLOSE_DELAY=-1",
        "rag.ai-python-url=http://127.0.0.1:18081",
        "rag.engine-rust-url=http://127.0.0.1:18082",
        "spring.servlet.multipart.max-file-size=1KB",
        "spring.servlet.multipart.max-request-size=2KB",
        "rag.security.exposure=local"
})
class MultipartErrorHandlingTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @LocalServerPort
    private int port;

    @MockitoBean
    private AiPythonClient aiPythonClient;

    @MockitoBean
    private EngineRustClient engineRustClient;

    @Test
    void malformedMultipartReturns400JsonDetail() throws Exception {
        HttpResponse<String> response = postMultipart("multipart/form-data", "not-a-valid-multipart-body");

        assertThat(response.statusCode()).isEqualTo(400);
        JsonNode body = MAPPER.readTree(response.body());
        assertThat(body.path("detail").asText()).isNotBlank();
    }

    @Test
    void oversizedUploadReturns413JsonDetail() throws Exception {
        String boundary = "----boundary";
        byte[] content = new byte[4096];
        Arrays.fill(content, (byte) 'a');
        String header = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"big.txt\"\r\n"
                + "Content-Type: text/plain\r\n\r\n";
        String footer = "\r\n--" + boundary + "--\r\n";
        byte[] head = header.getBytes(StandardCharsets.UTF_8);
        byte[] foot = footer.getBytes(StandardCharsets.UTF_8);
        byte[] body = new byte[head.length + content.length + foot.length];
        System.arraycopy(head, 0, body, 0, head.length);
        System.arraycopy(content, 0, body, head.length, content.length);
        System.arraycopy(foot, 0, body, head.length + content.length, foot.length);

        HttpResponse<String> response = postMultipart("multipart/form-data; boundary=" + boundary, body);

        assertThat(response.statusCode()).isEqualTo(413);
        JsonNode json = MAPPER.readTree(response.body());
        assertThat(json.path("detail").asText()).isNotBlank();
    }

    private HttpResponse<String> postMultipart(String contentType, String body) throws Exception {
        return postMultipart(contentType, body.getBytes(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> postMultipart(String contentType, byte[] body) throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/api/documents"))
                .header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
