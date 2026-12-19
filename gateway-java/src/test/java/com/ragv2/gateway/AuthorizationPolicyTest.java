package com.ragv2.gateway;

import com.ragv2.gateway.security.ApiKeyIdentity;
import com.ragv2.gateway.security.ApiPermission;
import com.ragv2.gateway.security.ApiRole;
import com.ragv2.gateway.security.AuthorizationPolicy;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class AuthorizationPolicyTest {

    private static ApiKeyIdentity identity(ApiRole... roles) {
        return new ApiKeyIdentity("k", "tenant-a", Set.of(roles), true);
    }

    @Test
    void mapsKnownEndpointsToPermissions() {
        assertThat(AuthorizationPolicy.requiredPermission("POST", "/v1/ingest"))
                .contains(ApiPermission.INGEST);
        assertThat(AuthorizationPolicy.requiredPermission("POST", "/v1/ingest/jobs"))
                .contains(ApiPermission.INGEST);
        assertThat(AuthorizationPolicy.requiredPermission("POST", "/api/documents"))
                .contains(ApiPermission.INGEST);
        assertThat(AuthorizationPolicy.requiredPermission("POST", "/v1/query"))
                .contains(ApiPermission.QUERY);
        assertThat(AuthorizationPolicy.requiredPermission("POST", "/api/query"))
                .contains(ApiPermission.QUERY);
        assertThat(AuthorizationPolicy.requiredPermission("POST", "/v1/embeddings"))
                .contains(ApiPermission.QUERY);
        assertThat(AuthorizationPolicy.requiredPermission("POST", "/v1/chat/completions"))
                .contains(ApiPermission.QUERY);
        assertThat(AuthorizationPolicy.requiredPermission("GET", "/v1/documents"))
                .contains(ApiPermission.READ);
        assertThat(AuthorizationPolicy.requiredPermission("GET", "/v1/documents/abc"))
                .contains(ApiPermission.READ);
        assertThat(AuthorizationPolicy.requiredPermission("GET", "/api/documents"))
                .contains(ApiPermission.READ);
        assertThat(AuthorizationPolicy.requiredPermission("GET", "/v1/ingest/jobs/123"))
                .contains(ApiPermission.READ);
        assertThat(AuthorizationPolicy.requiredPermission("GET", "/v1/models"))
                .contains(ApiPermission.READ);
        assertThat(AuthorizationPolicy.requiredPermission("DELETE", "/v1/documents/abc"))
                .contains(ApiPermission.DELETE);
        assertThat(AuthorizationPolicy.requiredPermission("DELETE", "/api/documents/abc"))
                .contains(ApiPermission.DELETE);
    }

    @Test
    void unknownProtectedPathsRequireAdminRole() {
        assertThat(AuthorizationPolicy.requiredPermission("GET", "/v1/not-real")).isEmpty();
        assertThat(AuthorizationPolicy.allows(identity(ApiRole.ADMIN), "GET", "/v1/not-real")).isTrue();
        assertThat(AuthorizationPolicy.allows(identity(ApiRole.READ), "GET", "/v1/not-real")).isFalse();
        assertThat(AuthorizationPolicy.allows(identity(ApiRole.INGEST), "POST", "/v1/ingest")).isTrue();
        assertThat(AuthorizationPolicy.allows(identity(ApiRole.READ), "POST", "/v1/ingest")).isFalse();
    }
}
