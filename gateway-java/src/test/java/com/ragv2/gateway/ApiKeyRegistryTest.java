package com.ragv2.gateway;

import com.ragv2.gateway.config.ApiKeysProperties;
import com.ragv2.gateway.config.SecurityProperties;
import com.ragv2.gateway.security.ApiKeyRegistry;
import com.ragv2.gateway.security.ApiKeyIdentity;
import com.ragv2.gateway.security.ApiPermission;
import com.ragv2.gateway.security.ApiRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApiKeyRegistryTest {
    private static final String KEY_A = "key-alpha-0123456789abcdef0123456789abcd";
    private static final String KEY_B = "key-bravo-0123456789abcdef0123456789abcd";
    private static final String KEY_C = "key-charlie-0123456789abcdef0123456789ab";
    private static final String LEGACY = "legacy-key-0123456789abcdef0123456789ab";
    private static final String PREVIOUS = "previous-key-0123456789abcdef01234567";
    private static final String SENTINEL = "sentinel-secret-key-0123456789abcdef0123";

    private static SecurityProperties props(String legacy, String previous) {
        return new SecurityProperties("auto", legacy, previous, "local", null);
    }

    private static ApiKeyRegistry registry(String json, String filePath, SecurityProperties security) {
        return new ApiKeyRegistry(new ApiKeysProperties(json, filePath), security);
    }

    private static String entry(String name, String key, String tenant, String rolesJson) {
        return "{\"name\":\"" + name + "\",\"key\":\"" + key + "\",\"tenant\":\"" + tenant
                + "\",\"roles\":" + rolesJson + "}";
    }

    @Test
    void loadsEnvJsonAndMapsNamesTenantsAndRoles() {
        String json = "[" + entry("alpha", KEY_A, "tenant-a", "[\"admin\"]") + ","
                + entry("bravo", KEY_B, "tenant-b", "[\"ingest\",\"read\"]") + "]";
        ApiKeyRegistry registry = registry(json, "", props(null, null));

        assertThat(registry.hasAnyKey()).isTrue();
        ApiKeyIdentity a = registry.authenticate(KEY_A).orElseThrow();
        assertThat(a.name()).isEqualTo("alpha");
        assertThat(a.tenant()).isEqualTo("tenant-a");
        assertThat(a.roles()).containsExactly(ApiRole.ADMIN);
        assertThat(a.authenticated()).isTrue();

        ApiKeyIdentity b = registry.authenticate(KEY_B).orElseThrow();
        assertThat(b.tenant()).isEqualTo("tenant-b");
        assertThat(b.roles()).containsExactlyInAnyOrder(ApiRole.INGEST, ApiRole.READ);

        assertThat(registry.authenticate("wrong-key-0123456789abcdef0123456789abcd")).isEmpty();
        assertThat(registry.authenticate(null)).isEmpty();
        assertThat(registry.authenticate("")).isEmpty();
    }

    @Test
    void loadsFileJson(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("keys.json");
        Files.writeString(file, "[" + entry("filekey", KEY_C, "tenant-c", "[\"query\"]") + "]",
                StandardCharsets.UTF_8);
        ApiKeyRegistry registry = registry("", file.toString(), props(null, null));

        ApiKeyIdentity identity = registry.authenticate(KEY_C).orElseThrow();
        assertThat(identity.name()).isEqualTo("filekey");
        assertThat(identity.tenant()).isEqualTo("tenant-c");
        assertThat(identity.roles()).containsExactly(ApiRole.QUERY);
    }

    @Test
    void legacyKeysMapToAdminDefaultIdentities() {
        ApiKeyRegistry registry = registry("", "", props(LEGACY, PREVIOUS));

        ApiKeyIdentity current = registry.authenticate(LEGACY).orElseThrow();
        assertThat(current.name()).isEqualTo("legacy");
        assertThat(current.tenant()).isEqualTo("default");
        assertThat(current.roles()).containsExactly(ApiRole.ADMIN);

        ApiKeyIdentity previous = registry.authenticate(PREVIOUS).orElseThrow();
        assertThat(previous.name()).isEqualTo("legacy-previous");
        assertThat(previous.tenant()).isEqualTo("default");
        assertThat(previous.roles()).containsExactly(ApiRole.ADMIN);
        assertThat(registry.hasAnyKey()).isTrue();
    }

    @Test
    void noKeysMeansHasAnyKeyFalseAndLocalAnonymousIsAdminDefault() {
        ApiKeyRegistry registry = registry("", "", props(null, null));
        assertThat(registry.hasAnyKey()).isFalse();
        ApiKeyIdentity local = registry.localAnonymous();
        assertThat(local.name()).isEqualTo("local");
        assertThat(local.tenant()).isEqualTo("default");
        assertThat(local.roles()).containsExactly(ApiRole.ADMIN);
        assertThat(local.authenticated()).isFalse();
    }

    @Test
    void identityPermissionMatrix() {
        assertThat(new ApiKeyIdentity("x", "t", Set.of(ApiRole.ADMIN), true).allows(ApiPermission.DELETE)).isTrue();
        assertThat(new ApiKeyIdentity("x", "t", Set.of(ApiRole.INGEST), true).allows(ApiPermission.READ)).isTrue();
        assertThat(new ApiKeyIdentity("x", "t", Set.of(ApiRole.INGEST), true).allows(ApiPermission.QUERY)).isFalse();
        assertThat(new ApiKeyIdentity("x", "t", Set.of(ApiRole.INGEST), true).allows(ApiPermission.DELETE)).isFalse();
        assertThat(new ApiKeyIdentity("x", "t", Set.of(ApiRole.QUERY), true).allows(ApiPermission.READ)).isTrue();
        assertThat(new ApiKeyIdentity("x", "t", Set.of(ApiRole.QUERY), true).allows(ApiPermission.INGEST)).isFalse();
        assertThat(new ApiKeyIdentity("x", "t", Set.of(ApiRole.READ), true).allows(ApiPermission.READ)).isTrue();
        assertThat(new ApiKeyIdentity("x", "t", Set.of(ApiRole.READ), true).allows(ApiPermission.QUERY)).isFalse();
    }

    @Test
    void rejectsBothEnvAndFile(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("keys.json");
        Files.writeString(file, "[]", StandardCharsets.UTF_8);
        assertThatThrownBy(() -> registry("[]", file.toString(), props(null, null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("RAG_API_KEYS_FILE");
    }

    @Test
    void rejectsMissingFile() {
        assertThatThrownBy(() -> registry("", "/nonexistent/rag-keys.json", props(null, null)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsMalformedJsonUnknownFieldAndMissingFieldWithoutLeakingKey() {
        assertThatThrownBy(() -> registry("[{\"name\":\"x\",\"key\":\"" + SENTINEL + "\",", "", props(null, null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining(SENTINEL);

        String unknown = "[{\"name\":\"alpha\",\"key\":\"" + SENTINEL
                + "\",\"tenant\":\"tenant-a\",\"roles\":[\"admin\"],\"extra\":true}]";
        assertThatThrownBy(() -> registry(unknown, "", props(null, null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining(SENTINEL);

        String missing = "[{\"name\":\"alpha\",\"tenant\":\"tenant-a\",\"roles\":[\"admin\"]}]";
        assertThatThrownBy(() -> registry(missing, "", props(null, null)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsDuplicateNameAndReservedNames() {
        String dup = "[" + entry("alpha", KEY_A, "tenant-a", "[\"admin\"]") + ","
                + entry("alpha", KEY_B, "tenant-b", "[\"read\"]") + "]";
        assertThatThrownBy(() -> registry(dup, "", props(null, null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining(KEY_B);

        String reserved = "[" + entry("legacy", KEY_A, "tenant-a", "[\"admin\"]") + "]";
        assertThatThrownBy(() -> registry(reserved, "", props(null, null)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsDuplicateKeyIncludingLegacyKey() {
        String dup = "[" + entry("alpha", KEY_A, "tenant-a", "[\"admin\"]") + ","
                + entry("bravo", KEY_A, "tenant-b", "[\"read\"]") + "]";
        assertThatThrownBy(() -> registry(dup, "", props(null, null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining(KEY_A);

        String legacyDup = "[" + entry("alpha", LEGACY, "tenant-a", "[\"admin\"]") + "]";
        assertThatThrownBy(() -> registry(legacyDup, "", props(LEGACY, null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining(LEGACY);
    }

    @Test
    void rejectsInvalidKeyTenantNameAndRoles() {
        // key too short
        assertThatThrownBy(() -> registry("[" + entry("alpha", "short", "tenant-a", "[\"admin\"]") + "]", "", props(null, null)))
                .isInstanceOf(IllegalStateException.class);
        // key with whitespace
        assertThatThrownBy(() -> registry("[" + entry("alpha", "k".repeat(16) + " " + "k".repeat(16), "tenant-a", "[\"admin\"]") + "]", "", props(null, null)))
                .isInstanceOf(IllegalStateException.class);

        for (String badTenant : new String[]{"Tenant-A", "-leading", "a b", "", "t".repeat(33)}) {
            assertThatThrownBy(() -> registry("[" + entry("alpha", KEY_A, badTenant, "[\"admin\"]") + "]", "", props(null, null)))
                    .as("tenant=%s", badTenant)
                    .isInstanceOf(IllegalStateException.class);
        }
        for (String badName : new String[]{"Alpha", "_leading", "a".repeat(33), ""}) {
            assertThatThrownBy(() -> registry("[" + entry(badName, KEY_A, "tenant-a", "[\"admin\"]") + "]", "", props(null, null)))
                    .as("name=%s", badName)
                    .isInstanceOf(IllegalStateException.class);
        }
        // empty roles, unknown role, uppercase role
        assertThatThrownBy(() -> registry("[" + entry("alpha", KEY_A, "tenant-a", "[]") + "]", "", props(null, null)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> registry("[" + entry("alpha", KEY_A, "tenant-a", "[\"superuser\"]") + "]", "", props(null, null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining(KEY_A);
        assertThatThrownBy(() -> registry("[" + entry("alpha", KEY_A, "tenant-a", "[\"ADMIN\"]") + "]", "", props(null, null)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsEmptyArrayAndMoreThan256Entries() {
        assertThatThrownBy(() -> registry("[]", "", props(null, null)))
                .isInstanceOf(IllegalStateException.class);

        String many = IntStream.range(0, 257)
                .mapToObj(i -> entry("k" + i, "key-" + i + "-0123456789abcdef0123456789ab", "tenant-a", "[\"read\"]"))
                .collect(Collectors.joining(",", "[", "]"));
        assertThatThrownBy(() -> registry(many, "", props(null, null)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void acceptsExactly256Entries() {
        String many = IntStream.range(0, 256)
                .mapToObj(i -> entry("k" + i, "key-" + i + "-0123456789abcdef0123456789ab", "tenant-a", "[\"read\"]"))
                .collect(Collectors.joining(",", "[", "]"));
        ApiKeyRegistry registry = registry(many, "", props(null, null));
        assertThat(registry.hasAnyKey()).isTrue();
        assertThat(registry.authenticate("key-255-0123456789abcdef0123456789ab")).isPresent();
    }

    @Test
    void rejectsReservedLegacyPreviousNameWithoutLegacyKeys() {
        String reserved = "[" + entry("legacy-previous", KEY_A, "tenant-a", "[\"admin\"]") + "]";
        assertThatThrownBy(() -> registry(reserved, "", props(null, null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining(KEY_A);
    }

    @Test
    void propertiesToStringNeverContainsRawKeysOrJson() {
        ApiKeysProperties apiKeys = new ApiKeysProperties(
                "[{\"name\":\"alpha\",\"key\":\"" + SENTINEL + "\",\"tenant\":\"tenant-a\",\"roles\":[\"admin\"]}]",
                "/tmp/" + SENTINEL + ".json");
        assertThat(apiKeys.toString())
                .doesNotContain(SENTINEL)
                .doesNotContain("tenant-a");

        SecurityProperties security = new SecurityProperties("auto", SENTINEL, LEGACY, "public", null);
        assertThat(security.toString())
                .doesNotContain(SENTINEL)
                .doesNotContain(LEGACY);
    }

    @Test
    void registryToStringNeverContainsKeysOrRawJson() {
        String json = "[" + entry("alpha", SENTINEL, "tenant-a", "[\"admin\"]") + "]";
        ApiKeyRegistry registry = registry(json, "", props(LEGACY, null));
        assertThat(registry.toString()).doesNotContain(SENTINEL).doesNotContain(LEGACY).doesNotContain("tenant-a");
    }
}
