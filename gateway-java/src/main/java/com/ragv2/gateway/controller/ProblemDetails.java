package com.ragv2.gateway.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

public final class ProblemDetails {
    public static final String REQUEST_ID_ATTRIBUTE = "rag.requestId";
    public static final String REQUEST_ID_HEADER = "X-Request-Id";
    public static final String PROBLEM_TYPE_PREFIX = "https://ragv2.local/problems/";

    private ProblemDetails() {
    }

    public static Map<String, Object> body(
            HttpServletRequest request,
            HttpStatus status,
            String code,
            String detail
    ) {
        return body(request, status, code, detail, null);
    }

    public static Map<String, Object> body(
            HttpServletRequest request,
            HttpStatus status,
            String code,
            String detail,
            Map<String, Object> extra
    ) {
        if (OpenAiErrors.isOpenAiPath(OpenAiErrors.requestPath(request))) {
            return OpenAiErrors.body(status, code, detail);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", PROBLEM_TYPE_PREFIX + code.replace('_', '-'));
        body.put("title", status.getReasonPhrase());
        body.put("status", status.value());
        body.put("detail", detail != null && !detail.isBlank() ? detail : status.getReasonPhrase());
        body.put("code", code);
        body.put("request_id", requestId(request));
        body.put("instance", instance(request));
        if (extra != null) {
            body.putAll(extra);
        }
        return body;
    }

    public static String requestId(HttpServletRequest request) {
        if (request != null) {
            Object value = request.getAttribute(REQUEST_ID_ATTRIBUTE);
            if (value instanceof String s && !s.isBlank()) {
                return s;
            }
        }
        return UUID.randomUUID().toString();
    }

    public static String instance(HttpServletRequest request) {
        if (request == null) {
            return "/";
        }
        String uri = RequestPaths.path(request);
        int queryIndex = uri.indexOf('?');
        if (queryIndex >= 0) {
            uri = uri.substring(0, queryIndex);
        }
        return uri.isBlank() ? "/" : uri;
    }

    public static ResponseEntity<Map<String, Object>> responseEntity(
            HttpServletRequest request,
            HttpStatus status,
            String code,
            String detail,
            Map<String, Object> extra,
            Map<String, String> headers
    ) {
        boolean openAi = OpenAiErrors.isOpenAiPath(OpenAiErrors.requestPath(request));
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status)
                .contentType(openAi ? MediaType.APPLICATION_JSON : MediaType.APPLICATION_PROBLEM_JSON);
        if (headers != null) {
            headers.forEach(builder::header);
        }
        return builder.body(body(request, status, code, detail, extra));
    }

    public static void write(
            HttpServletRequest request,
            HttpServletResponse response,
            ObjectMapper mapper,
            HttpStatus status,
            String code,
            String detail,
            Map<String, Object> extra,
            Map<String, String> headers
    ) throws IOException {
        boolean openAi = OpenAiErrors.isOpenAiPath(OpenAiErrors.requestPath(request));
        response.setStatus(status.value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(openAi
                ? MediaType.APPLICATION_JSON_VALUE
                : MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        if (headers != null) {
            headers.forEach(response::setHeader);
        }
        mapper.writeValue(response.getOutputStream(), body(request, status, code, detail, extra));
    }
}
