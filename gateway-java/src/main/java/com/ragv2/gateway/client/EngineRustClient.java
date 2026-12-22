package com.ragv2.gateway.client;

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
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;

@Component
public class EngineRustClient {
    private static final String SERVICE = "engine-rust";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final RestClient restClient;
    private final GatewayMetrics metrics;

    @Autowired
    public EngineRustClient(AppProperties properties, TimeoutProperties timeoutProperties, GatewayMetrics metrics) {
        this(buildHttp11RestClient(properties.engineRustUrl(), timeoutProperties.engineRustMs()), metrics);
    }

    public EngineRustClient(AppProperties properties, GatewayMetrics metrics) {
        this(properties, new TimeoutProperties(), metrics);
    }

    public EngineRustClient(RestClient restClient) {
        this(restClient, null);
    }

    public EngineRustClient(RestClient restClient, GatewayMetrics metrics) {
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

    private static void applyRequestId(HttpHeaders headers) {
        String requestId = MDC.get("request_id");
        if (requestId != null && !requestId.isBlank()) {
            headers.set("X-Request-Id", requestId);
        }
    }

    public Map<String, Object> health() {
        try {
            return restClient.get()
                    .uri("/health")
                    .headers(EngineRustClient::applyRequestId)
                    .retrieve()
                    .body(new ParameterizedTypeReference<>() {});
        } catch (Exception ex) {
            return Map.of("status", "unreachable", "error", ex.getMessage() != null ? ex.getMessage() : "connection failed");
        }
    }

    public Dtos.ChunkResponse chunk(Dtos.ChunkRequest request) {
        try {
            return restClient.post()
                    .uri("/chunk")
                    .headers(EngineRustClient::applyRequestId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(request)
                    .retrieve()
                    .body(Dtos.ChunkResponse.class);
        } catch (RestClientResponseException ex) {
            throw translate(ex);
        } catch (RestClientException ex) {
            recordUpstreamFailure();
            throw new UpstreamServiceException(502, SERVICE, "Could not reach engine-rust /chunk: " + ex.getMessage());
        }
    }

    public Dtos.IndexResponse index(Dtos.IndexRequest request) {
        try {
            return restClient.post()
                    .uri("/index")
                    .headers(EngineRustClient::applyRequestId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(request)
                    .retrieve()
                    .body(Dtos.IndexResponse.class);
        } catch (RestClientResponseException ex) {
            throw translate(ex);
        } catch (RestClientException ex) {
            recordUpstreamFailure();
            throw new UpstreamServiceException(502, SERVICE, "Could not reach engine-rust /index: " + ex.getMessage());
        }
    }

    public Dtos.SearchResponse search(Dtos.SearchRequest request) {
        try {
            return restClient.post()
                    .uri("/search")
                    .headers(EngineRustClient::applyRequestId)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(request)
                    .retrieve()
                    .body(Dtos.SearchResponse.class);
        } catch (RestClientResponseException ex) {
            throw translate(ex);
        } catch (RestClientException ex) {
            recordUpstreamFailure();
            throw new UpstreamServiceException(502, SERVICE, "Could not reach engine-rust /search: " + ex.getMessage());
        }
    }

    public Dtos.DeleteIndexResponse deleteDocument(String tenantId, String docId) {
        try {
            return restClient.delete()
                    .uri("/documents/{docId}?tenant_id={tenantId}", docId, tenantId)
                    .headers(EngineRustClient::applyRequestId)
                    .retrieve()
                    .body(Dtos.DeleteIndexResponse.class);
        } catch (RestClientResponseException ex) {
            throw translate(ex);
        } catch (RestClientException ex) {
            recordUpstreamFailure();
            throw new UpstreamServiceException(502, SERVICE, "Could not reach engine-rust DELETE: " + ex.getMessage());
        }
    }

    private UpstreamServiceException translate(RestClientResponseException ex) {
        recordUpstreamFailure();
        String raw = ex.getResponseBodyAsString();
        String detail = raw;
        try {
            JsonNode node = MAPPER.readTree(raw);
            if (node.has("detail")) {
                JsonNode detailNode = node.get("detail");
                detail = detailNode.isTextual() ? detailNode.asText() : detailNode.toString();
            }
        } catch (Exception ignored) {
        }
        if (detail == null || detail.isBlank()) {
            detail = ex.getStatusText();
        }
        return new UpstreamServiceException(ex.getStatusCode().value(), SERVICE, detail);
    }
}
