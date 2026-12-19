package com.ragv2.gateway;

import com.ragv2.gateway.controller.OpenAiErrors;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class OpenAiErrorsTest {
    @Test
    void recognizesOpenAiPathsOnly() {
        assertThat(OpenAiErrors.isOpenAiPath("/v1/embeddings")).isTrue();
        assertThat(OpenAiErrors.isOpenAiPath("/v1/chat/completions")).isTrue();
        assertThat(OpenAiErrors.isOpenAiPath("/v1/models")).isTrue();
        assertThat(OpenAiErrors.isOpenAiPath("/v1/models/")).isTrue();
        assertThat(OpenAiErrors.isOpenAiPath("/v1/models/anything")).isTrue();
        assertThat(OpenAiErrors.isOpenAiPath("/v1/models/a/b")).isTrue();

        assertThat(OpenAiErrors.isOpenAiPath("/v1/embeddings/")).isFalse();
        assertThat(OpenAiErrors.isOpenAiPath("/v1/embeddings/foo")).isFalse();
        assertThat(OpenAiErrors.isOpenAiPath("/v1/chat/completions/")).isFalse();
        assertThat(OpenAiErrors.isOpenAiPath("/v1/chat/completions/foo")).isFalse();
        assertThat(OpenAiErrors.isOpenAiPath("/v1/modelsx")).isFalse();
        assertThat(OpenAiErrors.isOpenAiPath("/v1/models-foo")).isFalse();
        assertThat(OpenAiErrors.isOpenAiPath("/v1/query")).isFalse();
        assertThat(OpenAiErrors.isOpenAiPath("/api/query")).isFalse();
        assertThat(OpenAiErrors.isOpenAiPath("")).isFalse();
        assertThat(OpenAiErrors.isOpenAiPath(null)).isFalse();
    }

    @Test
    void mapsStatusToOpenAiTypeAndExactEnvelopeShape() {
        @SuppressWarnings("unchecked")
        Map<String, Object> rate = OpenAiErrors.body(HttpStatus.TOO_MANY_REQUESTS, "rate_limited", "Slow down.");
        Map<String, Object> error = (Map<String, Object>) rate.get("error");
        assertThat(error).containsOnlyKeys("message", "type", "param", "code");
        assertThat(error).containsEntry("message", "Slow down.");
        assertThat(error).containsEntry("type", "rate_limit_error");
        assertThat(error).containsEntry("param", null);
        assertThat(error).containsEntry("code", "rate_limited");
        assertThat(new java.util.ArrayList<>(error.keySet()))
                .containsExactly("message", "type", "param", "code");

        for (HttpStatus server : new HttpStatus[]{HttpStatus.INTERNAL_SERVER_ERROR, HttpStatus.BAD_GATEWAY, HttpStatus.SERVICE_UNAVAILABLE}) {
            @SuppressWarnings("unchecked")
            Map<String, Object> inner = (Map<String, Object>) OpenAiErrors
                    .body(server, "upstream_unavailable", "Upstream service returned an error.")
                    .get("error");
            assertThat(inner.get("type")).isEqualTo("server_error");
        }
        for (HttpStatus client : new HttpStatus[]{
                HttpStatus.BAD_REQUEST, HttpStatus.UNAUTHORIZED, HttpStatus.FORBIDDEN,
                HttpStatus.NOT_FOUND, HttpStatus.CONFLICT, HttpStatus.PAYLOAD_TOO_LARGE
        }) {
            @SuppressWarnings("unchecked")
            Map<String, Object> inner = (Map<String, Object>) OpenAiErrors
                    .body(client, "some_code", "Some detail.")
                    .get("error");
            assertThat(inner.get("type")).isEqualTo("invalid_request_error");
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> blankDetail = (Map<String, Object>) OpenAiErrors
                .body(HttpStatus.BAD_REQUEST, "validation_error", " ")
                .get("error");
        assertThat(blankDetail.get("message")).isEqualTo("Bad Request");
    }
}
