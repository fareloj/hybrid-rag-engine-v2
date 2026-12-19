package com.ragv2.gateway.security;

import com.ragv2.gateway.controller.AuthFilter;
import jakarta.servlet.http.HttpServletRequest;

import java.util.Set;

public record RequestIdentity(
        String name,
        String tenant,
        Set<ApiRole> roles,
        boolean authenticated
) {
    public RequestIdentity {
        roles = roles == null ? Set.of() : Set.copyOf(roles);
    }

    public static RequestIdentity from(HttpServletRequest request) {
        if (request != null) {
            Object attribute = request.getAttribute(AuthFilter.IDENTITY_ATTRIBUTE);
            if (attribute instanceof ApiKeyIdentity identity) {
                return new RequestIdentity(
                        identity.name(), identity.tenant(), identity.roles(), identity.authenticated());
            }
            if (attribute instanceof RequestIdentity identity) {
                return identity;
            }
        }
        ApiKeyIdentity local = ApiKeyIdentity.localAnonymous();
        return new RequestIdentity(local.name(), local.tenant(), local.roles(), local.authenticated());
    }

    public boolean allows(ApiPermission permission) {
        return new ApiKeyIdentity(name, tenant, roles, authenticated).allows(permission);
    }
}
