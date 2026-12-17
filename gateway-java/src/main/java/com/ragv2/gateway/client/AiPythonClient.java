package com.ragv2.gateway.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.config.AppProperties;
import com.ragv2.gateway.model.Dtos;
import com.ragv2.gateway.model.UpstreamServiceException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.util.List;
import java.util.Map;

@Component
public class AiPythonClient {
    private static final String SERVICE = "ai-python";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final RestClient restClient;

    @Autowired
    public AiPythonClient(AppProperties properties) {
        this(RestClient.builder().baseUrl(properties.aiPythonUrl()).build());
    }

    public AiPythonClient(RestClient restClient) {
        this.restClient = restClient;
    }

    public Map<String, Object> health() {
        try {
            return restClient.get()
                    .uri("/health")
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
            return restClient.post()
                    .uri("/parse")
                    .contentType(MediaType.MULTIPART_FORM_DATA)
                    .body(body)
                    .retrieve()
                    .body(Dtos.ParseResponse.class);
        } catch (RestClientResponseException ex) {
            throw translate(ex);
        } catch (RestClientException ex) {
            throw new UpstreamServiceException(502, SERVICE, "Could not reach ai-python /parse: " + ex.getMessage());
        }
    }

    public Dtos.EmbedResponse embed(List<String> texts) {
        try {
            return restClient.post()
                    .uri("/embed")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(new Dtos.EmbedRequest(texts))
                    .retrieve()
                    .body(Dtos.EmbedResponse.class);
        } catch (RestClientResponseException ex) {
            throw translate(ex);
        } catch (RestClientException ex) {
            throw new UpstreamServiceException(502, SERVICE, "Could not reach ai-python /embed: " + ex.getMessage());
        }
    }

    public Dtos.GenerateResponse generate(String question, List<Dtos.GenerateChunk> chunks) {
        try {
            return restClient.post()
                    .uri("/generate")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(new Dtos.GenerateRequest(question, chunks))
                    .retrieve()
                    .body(Dtos.GenerateResponse.class);
        } catch (RestClientResponseException ex) {
            throw translate(ex);
        } catch (RestClientException ex) {
            throw new UpstreamServiceException(502, SERVICE, "Could not reach ai-python /generate: " + ex.getMessage());
        }
    }

    private UpstreamServiceException translate(RestClientResponseException ex) {
        String raw = ex.getResponseBodyAsString();
        String detail = raw;
        try {
            JsonNode node = MAPPER.readTree(raw);
            if (node.has("detail")) {
                detail = node.get("detail").asText();
            }
        } catch (Exception ignored) {
        }
        if (detail == null || detail.isBlank()) {
            detail = ex.getStatusText();
        }
        return new UpstreamServiceException(ex.getStatusCode().value(), SERVICE, detail);
    }
}
