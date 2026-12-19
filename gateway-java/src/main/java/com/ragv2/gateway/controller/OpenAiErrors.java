package com.ragv2.gateway.controller;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;

import java.util.LinkedHashMap;
import java.util.Map;

public final class OpenAiErrors {
    private OpenAiErrors() {
    }

    public static boolean isOpenAiPath(String path) {
        if (path == null) {
            return false;
        }
        return "/v1/embeddings".equals(path)
                || "/v1/chat/completions".equals(path)
                || "/v1/models".equals(path)
                || path.startsWith("/v1/models/");
    }

    public static String requestPath(HttpServletRequest request) {
        if (request == null) {
            return "/";
        }
        String path = request.getRequestURI();
        if (path == null || path.isBlank()) {
            return "/";
        }
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            return path.substring(contextPath.length());
        }
        return path;
    }

    public static Map<String, Object> body(HttpStatus status, String code, String detail) {
        HttpStatus effective = status != null ? status : HttpStatus.INTERNAL_SERVER_ERROR;
        String message = detail != null && !detail.isBlank()
                ? detail
                : effective.getReasonPhrase();
        String type;
        if (effective.value() == 429) {
            type = "rate_limit_error";
        } else if (effective.value() >= 500) {
            type = "server_error";
        } else {
            type = "invalid_request_error";
        }
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("message", message);
        error.put("type", type);
        error.put("param", null);
        error.put("code", code);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error);
        return body;
    }
}
