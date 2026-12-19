package com.ragv2.gateway.security;

import java.util.Set;

public record ApiKeyIdentity(
        String name,
        String tenant,
        Set<ApiRole> roles,
        boolean authenticated
) {
    public ApiKeyIdentity {
        roles = roles == null ? Set.of() : Set.copyOf(roles);
    }

    public static ApiKeyIdentity localAnonymous() {
        return new ApiKeyIdentity("local", "default", Set.of(ApiRole.ADMIN), false);
    }

    public boolean allows(ApiPermission permission) {
        if (permission == null) {
            return false;
        }
        if (roles.contains(ApiRole.ADMIN)) {
            return true;
        }
        return switch (permission) {
            case READ -> roles.contains(ApiRole.READ)
                    || roles.contains(ApiRole.QUERY)
                    || roles.contains(ApiRole.INGEST);
            case INGEST -> roles.contains(ApiRole.INGEST);
            case QUERY -> roles.contains(ApiRole.QUERY);
            case DELETE -> false;
        };
    }
}
