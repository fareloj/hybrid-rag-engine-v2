package com.ragv2.gateway.model;

public class UpstreamServiceException extends RuntimeException {
    private final int statusCode;
    private final String service;
    private final String detail;

    public UpstreamServiceException(int statusCode, String service, String detail) {
        super("[" + service + "] HTTP " + statusCode + ": " + detail);
        this.statusCode = statusCode;
        this.service = service;
        this.detail = detail;
    }

    public int getStatusCode() {
        return statusCode;
    }

    public String getService() {
        return service;
    }

    public String getDetail() {
        return detail;
    }
}
