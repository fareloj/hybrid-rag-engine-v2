package com.ragv2.gateway.service;

import org.springframework.http.HttpStatus;

import java.util.Map;

public class ApiProblemException extends RuntimeException {
    private final HttpStatus status;
    private final String code;
    private final String detail;
    private final Map<String, String> headers;

    public ApiProblemException(HttpStatus status, String code, String detail) {
        this(status, code, detail, null);
    }

    public ApiProblemException(HttpStatus status, String code, String detail, Map<String, String> headers) {
        super(detail);
        this.status = status;
        this.code = code;
        this.detail = detail;
        this.headers = headers;
    }

    public HttpStatus getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }

    public String getDetail() {
        return detail;
    }

    public Map<String, String> getHeaders() {
        return headers;
    }
}
