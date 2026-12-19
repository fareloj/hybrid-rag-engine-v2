package com.ragv2.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.client.AiPythonClient;
import com.ragv2.gateway.model.Dtos;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class EmbedUsageContractTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private MockWebServer server;
    private AiPythonClient client;

    @BeforeEach
    void setUp() throws Exception {
        server = new MockWebServer();
        server.start();
        client = new AiPythonClient(RestClient.builder().baseUrl(server.url("/").toString()).build());
    }

    @AfterEach
    void tearDown() throws Exception {
        server.shutdown();
    }

    @Test
    void deserializesOptionalUsageAndPreservesLegacyShape() throws Exception {
        Dtos.EmbedResponse legacy = MAPPER.readValue(
                "{\"vectors\":[[0.5,0.5]],\"model\":\"m\",\"dim\":2}",
                Dtos.EmbedResponse.class);
        assertThat(legacy.vectors()).containsExactly(List.of(0.5, 0.5));
        assertThat(legacy.model()).isEqualTo("m");
        assertThat(legacy.dim()).isEqualTo(2);
        assertThat(legacy.usage()).isNull();

        Dtos.EmbedResponse withUsage = MAPPER.readValue(
                "{\"vectors\":[[1.0]],\"model\":\"m\",\"dim\":1,"
                        + "\"usage\":{\"prompt_tokens\":4,\"total_tokens\":4}}",
                Dtos.EmbedResponse.class);
        assertThat(withUsage.usage()).containsEntry("prompt_tokens", 4).containsEntry("total_tokens", 4);

        Dtos.EmbedResponse explicitNull = MAPPER.readValue(
                "{\"vectors\":[],\"model\":\"m\",\"dim\":0,\"usage\":null}",
                Dtos.EmbedResponse.class);
        assertThat(explicitNull.usage()).isNull();

        Dtos.EmbedResponse threeArg = new Dtos.EmbedResponse(List.of(List.of(0.25, 0.75)), "m", 2);
        assertThat(threeArg.usage()).isNull();
        Dtos.EmbedResponse fourArg = new Dtos.EmbedResponse(
                List.of(List.of(0.25, 0.75)), "m", 2, Map.of("prompt_tokens", 2, "total_tokens", 2));
        assertThat(fourArg.usage()).containsEntry("prompt_tokens", 2);
    }

    @Test
    void clientRoundtripParsesUsageFromEmbedResponse() throws Exception {
        server.enqueue(new MockResponse()
                .setHeader("Content-Type", "application/json")
                .setBody("""
                        {"vectors":[[0.1,0.9]],"model":"gemini-embedding-2","dim":2,
                         "usage":{"prompt_tokens":7,"total_tokens":7}}
                        """));
        Dtos.EmbedResponse response = client.embed(List.of("hello"));
        assertThat(response.vectors()).containsExactly(List.of(0.1, 0.9));
        assertThat(response.usage())
                .containsEntry("prompt_tokens", 7)
                .containsEntry("total_tokens", 7);
        RecordedRequest request = server.takeRequest();
        assertThat(request.getPath()).isEqualTo("/embed");
        assertThat(request.getBody().readString(StandardCharsets.UTF_8)).isEqualTo("{\"texts\":[\"hello\"]}");
        assertThat(request.getHeader("Authorization")).isNull();
    }
}
