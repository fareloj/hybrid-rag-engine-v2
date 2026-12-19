package com.ragv2.gateway.security;

import java.util.Optional;

public final class AuthorizationPolicy {
    private AuthorizationPolicy() {}

    /**
     * Required permission for a protected path/method, or empty when only the
     * admin role may proceed (deny-by-default for future endpoints).
     */
    public static Optional<ApiPermission> requiredPermission(String method, String path) {
        if (method == null || path == null) {
            return Optional.empty();
        }
        String m = method.toUpperCase(java.util.Locale.ROOT);
        if ("POST".equals(m)) {
            if (path.equals("/v1/ingest") || path.equals("/v1/ingest/jobs")
                    || path.equals("/api/documents")) {
                return Optional.of(ApiPermission.INGEST);
            }
            if (path.equals("/v1/query") || path.equals("/api/query")
                    || path.equals("/v1/embeddings") || path.equals("/v1/chat/completions")) {
                return Optional.of(ApiPermission.QUERY);
            }
        } else if ("GET".equals(m)) {
            if (path.equals("/v1/documents") || path.startsWith("/v1/documents/")
                    || path.equals("/api/documents") || path.startsWith("/api/documents/")
                    || path.startsWith("/v1/ingest/jobs/")
                    || path.equals("/v1/models") || path.startsWith("/v1/models/")) {
                return Optional.of(ApiPermission.READ);
            }
        } else if ("DELETE".equals(m)) {
            if (path.startsWith("/v1/documents/") || path.startsWith("/api/documents/")) {
                return Optional.of(ApiPermission.DELETE);
            }
        }
        return Optional.empty();
    }

    public static boolean allows(ApiKeyIdentity identity, String method, String path) {
        if (identity == null) {
            return false;
        }
        Optional<ApiPermission> required = requiredPermission(method, path);
        if (required.isPresent()) {
            return identity.allows(required.get());
        }
        return identity.roles().contains(ApiRole.ADMIN);
    }

    public static boolean allows(RequestIdentity identity, String method, String path) {
        if (identity == null) {
            return false;
        }
        return allows(new ApiKeyIdentity(
                identity.name(), identity.tenant(), identity.roles(), identity.authenticated()), method, path);
    }
}
