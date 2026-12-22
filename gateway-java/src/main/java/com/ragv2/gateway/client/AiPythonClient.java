package com.ragv2.gateway.client;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.config.AppProperties;
import com.ragv2.gateway.config.TimeoutProperties;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.service.GatewayMetrics;
import com.ragv2.gateway.model.UpstreamServiceException;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

@Component
public class AiPythonClient {
    private static final String SERVICE = "ai-python";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_STREAM_ERROR_BODY_BYTES = 64 * 1024;
    private static final String REQUEST_ID_MDC_KEY = "request_id";
    private static final String REQUEST_ID_HEADER = "X-Request-Id";

    private final RestClient restClient;
    private final GatewayMetrics metrics;

    public interface StreamHandler {
        void onDelta(String text);

        void onDone(String model, Map<String, Object> usage);
    }

    @Autowired
    public AiPythonClient(AppProperties properties, TimeoutProperties timeoutProperties, GatewayMetrics metrics) {
        this(buildHttp11RestClient(properties.aiPythonUrl(), timeoutProperties.aiPythonMs()), metrics);
    }

    public AiPythonClient(AppProperties properties, GatewayMetrics metrics) {
        this(properties, new TimeoutProperties(), metrics);
    }

    public AiPythonClient(RestClient restClient) {
        this(restClient, null);
    }

    public AiPythonClient(RestClient restClient, GatewayMetrics metrics) {
        this.restClient = restClient;
        this.metrics = metrics;
    }

    private void recordUpstreamFailure() {
        if (metrics != null) {
            metrics.recordUpstreamFailure(SERVICE);
        }
    }

    private static RestClient buildHttp11RestClient(String baseUrl, int readTimeoutMs) {
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofMillis(readTimeoutMs));
        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(factory)
                .build();
    }

    public Map<String, Object> health() {
        try {
            return restClient.get()
                    .uri("/health")
                    .headers(headers -> applyRequestId(headers::set))
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
        } catch (Exception ex) {
            return Map.of("status", "unreachable", "error", ex.getMessage() != null ? ex.getMessage() : "connection failed");
        }
    }

    public Dtos.ParseResponse parse(String filename, byte[] bytes) {
        ByteArrayResource resource = new ByteArrayResource(bytes) {
            @Override
            public String getFilename() {
                return filename;
            }
        };
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        body.add("file", resource);

        try {
            return withRequestId(restClient.post()
                    .uri("/parse")
                    .contentType(MediaType.MULTIPART_FORM_DATA))
                    .body(body)
                    .retrieve()
                    .body(Dtos.ParseResponse.class);
        } catch (RestClientResponseException ex) {
            throw translate(ex);
        } catch (RestClientException ex) {
            recordUpstreamFailure();
            throw new UpstreamServiceException(502, SERVICE, "Could not reach ai-python /parse: " + ex.getMessage());
        }
    }

    public Dtos.EmbedResponse embed(List<String> texts) {
        try {
            return withRequestId(restClient.post()
                    .uri("/embed")
                    .contentType(MediaType.APPLICATION_JSON))
                    .body(new Dtos.EmbedRequest(texts))
                    .retrieve()
                    .body(Dtos.EmbedResponse.class);
        } catch (RestClientResponseException ex) {
            throw translate(ex);
        } catch (RestClientException ex) {
            recordUpstreamFailure();
            throw new UpstreamServiceException(502, SERVICE, "Could not reach ai-python /embed: " + ex.getMessage());
        }
    }

    public Dtos.GenerateResponse generate(String question, List<Dtos.GenerateChunk> chunks) {
        try {
            return withRequestId(restClient.post()
                    .uri("/generate")
                    .contentType(MediaType.APPLICATION_JSON))
                    .body(new Dtos.GenerateRequest(question, chunks))
                    .retrieve()
                    .body(Dtos.GenerateResponse.class);
        } catch (RestClientResponseException ex) {
            throw translate(ex);
        } catch (RestClientException ex) {
            recordUpstreamFailure();
            throw new UpstreamServiceException(502, SERVICE, "Could not reach ai-python /generate: " + ex.getMessage());
        }
    }

    public void streamGenerate(String question, List<Dtos.GenerateChunk> chunks, StreamHandler handler) {
        try {
            withRequestId(restClient.post()
                    .uri("/generate/stream")
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.TEXT_EVENT_STREAM))
                    .body(new Dtos.GenerateRequest(question, chunks))
                    .exchange((request, response) -> {
                        if (response.getStatusCode().is2xxSuccessful()) {
                            parseEventStream(response.getBody(), handler);
                            return null;
                        }
                        int status = response.getStatusCode().value();
                        String raw;
                        try (InputStream body = response.getBody()) {
                            raw = readBoundedUtf8(body, MAX_STREAM_ERROR_BODY_BYTES);
                        } catch (IOException ex) {
                            recordUpstreamFailure();
                            throw new UpstreamServiceException(
                                    502, SERVICE, "Streaming generation service is unavailable.");
                        }
                        throw translateStatus(status, raw, response.getStatusText());
                    });
        } catch (RestClientException ex) {
            recordUpstreamFailure();
            throw new UpstreamServiceException(
                    502, SERVICE, "Streaming generation service is unavailable.");
        }
    }

    private static RestClient.RequestBodySpec withRequestId(RestClient.RequestBodySpec spec) {
        String requestId = MDC.get(REQUEST_ID_MDC_KEY);
        if (requestId != null && !requestId.isBlank()) {
            spec.header(REQUEST_ID_HEADER, requestId);
        }
        return spec;
    }

    private static void applyRequestId(java.util.function.BiConsumer<String, String> headerSetter) {
        String requestId = MDC.get(REQUEST_ID_MDC_KEY);
        if (requestId != null && !requestId.isBlank()) {
            headerSetter.accept(REQUEST_ID_HEADER, requestId);
        }
    }

    private void parseEventStream(InputStream body, StreamHandler handler) {
        boolean doneSeen = false;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(body, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.endsWith("\r")) {
                    line = line.substring(0, line.length() - 1);
                }
                if (line.isBlank() || !line.startsWith("data:")) {
                    continue;
                }
                String payload = line.substring(5).trim();
                JsonNode event;
                try {
                    event = MAPPER.readTree(payload);
                } catch (Exception ex) {
                    throw malformedStream();
                }
                if (event == null || !event.isObject()) {
                    throw malformedStream();
                }
                JsonNode typeNode = event.get("type");
                if (typeNode == null || !typeNode.isTextual()) {
                    throw malformedStream();
                }
                String type = typeNode.textValue();
                if ("delta".equals(type)) {
                    JsonNode textNode = event.get("text");
                    if (textNode == null || !textNode.isTextual()) {
                        throw malformedStream();
                    }
                    handler.onDelta(textNode.textValue());
                } else if ("done".equals(type)) {
                    String model = null;
                    JsonNode modelNode = event.get("model");
                    if (modelNode != null && !modelNode.isNull()) {
                        if (!modelNode.isTextual()) {
                            throw malformedStream();
                        }
                        model = modelNode.textValue();
                    }
                    Map<String, Object> usage = null;
                    JsonNode usageNode = event.get("usage");
                    if (usageNode != null && !usageNode.isNull()) {
                        if (!usageNode.isObject()) {
                            throw malformedStream();
                        }
                        try {
                            usage = MAPPER.convertValue(
                                    usageNode, new TypeReference<Map<String, Object>>() {});
                        } catch (IllegalArgumentException ex) {
                            throw malformedStream();
                        }
                    }
                    handler.onDone(model, usage);
                    doneSeen = true;
                    return;
                } else if ("error".equals(type)) {
                    int status = 502;
                    JsonNode statusNode = event.get("status");
                    if (statusNode != null && !statusNode.isNull()) {
                        if (!statusNode.isIntegralNumber()) {
                            throw malformedStream();
                        }
                        status = statusNode.asInt();
                    }
                    JsonNode messageNode = event.get("message");
                    if (messageNode == null || !messageNode.isTextual()) {
                        throw malformedStream();
                    }
                    recordUpstreamFailure();
                    throw new UpstreamServiceException(status, SERVICE, messageNode.textValue());
                } else {
                    throw malformedStream();
                }
            }
        } catch (IOException ex) {
            if (doneSeen) {
                // The done callback already completed; a close failure must not turn success into 502.
                return;
            }
            recordUpstreamFailure();
            throw new UpstreamServiceException(502, SERVICE, "Streaming generation service is unavailable.");
        }
        if (!doneSeen) {
            recordUpstreamFailure();
            throw new UpstreamServiceException(
                    502, SERVICE, "Streaming generation API ended unexpectedly.");
        }
    }

    private UpstreamServiceException malformedStream() {
        recordUpstreamFailure();
        return new UpstreamServiceException(
                502, SERVICE, "Streaming generation API returned malformed data.");
    }

    private static String readBoundedUtf8(InputStream input, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int total = 0;
        int read;
        while (total < maxBytes && (read = input.read(buffer)) != -1) {
            int remaining = maxBytes - total;
            int toWrite = Math.min(read, remaining);
            out.write(buffer, 0, toWrite);
            total += toWrite;
            if (toWrite < read) {
                break;
            }
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    UpstreamServiceException translateStatus(int status, String raw, String statusText) {
        recordUpstreamFailure();
        String detail = raw;
        if (raw != null && !raw.isBlank()) {
            try {
                JsonNode node = MAPPER.readTree(raw);
                if (node != null && node.has("detail")) {
                    JsonNode detailNode = node.get("detail");
                    detail = detailNode.isTextual() ? detailNode.asText() : detailNode.toString();
                }
            } catch (Exception ignored) {
            }
        }
        if (detail == null || detail.isBlank()) {
            detail = statusText;
        }
        if (detail == null || detail.isBlank()) {
            detail = "Upstream service error.";
        }
        return new UpstreamServiceException(status, SERVICE, detail);
    }

    private UpstreamServiceException translate(RestClientResponseException ex) {
        return translateStatus(ex.getStatusCode().value(), ex.getResponseBodyAsString(), ex.getStatusText());
    }
}
