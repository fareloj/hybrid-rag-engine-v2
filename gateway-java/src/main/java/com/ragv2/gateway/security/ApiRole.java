package com.ragv2.gateway.security;

public enum ApiRole {
    ADMIN,
    INGEST,
    QUERY,
    READ;

    public static ApiRole fromJson(String value) {
        if (value == null) {
            throw new IllegalArgumentException("Invalid API key role.");
        }
        return switch (value) {
            case "admin" -> ADMIN;
            case "ingest" -> INGEST;
            case "query" -> QUERY;
            case "read" -> READ;
            default -> throw new IllegalArgumentException("Invalid API key role.");
        };
    }
}
