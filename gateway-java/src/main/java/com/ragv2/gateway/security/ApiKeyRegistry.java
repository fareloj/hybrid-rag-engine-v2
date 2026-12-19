package com.ragv2.gateway.security;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.config.ApiKeysProperties;
import com.ragv2.gateway.config.SecurityProperties;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

@Component
public class ApiKeyRegistry {
    private static final Pattern NAME_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,31}$");
    private static final Pattern TENANT_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,31}$");
    private static final Set<String> RESERVED_NAMES = Set.of("legacy", "legacy-previous");
    private static final int MAX_ENTRIES = 256;

    private record HashedEntry(byte[] hash, ApiKeyIdentity identity) {}

    private record ConfigEntry(String name, String key, String tenant, List<String> roles) {}

    private final List<HashedEntry> entries;

    public ApiKeyRegistry(ApiKeysProperties apiKeys, SecurityProperties security) {
        List<HashedEntry> loaded = new ArrayList<>();
        Set<String> names = new HashSet<>(RESERVED_NAMES);
        Set<String> keyHashes = new HashSet<>();

        addLegacy(loaded, keyHashes, security.apiKey(), "legacy");
        addLegacy(loaded, keyHashes, security.apiKeyPrevious(), "legacy-previous");

        List<ConfigEntry> configured = loadConfigured(apiKeys);
        for (ConfigEntry entry : configured) {
            validateConfigured(entry, names, keyHashes);
            Set<ApiRole> roles = new LinkedHashSet<>();
            for (String role : entry.roles()) {
                try {
                    roles.add(ApiRole.fromJson(role));
                } catch (IllegalArgumentException ex) {
                    throw new IllegalStateException("Invalid role in RAG_API_KEYS entry.");
                }
            }
            byte[] hash = hash(entry.key());
            keyHashes.add(hex(hash));
            loaded.add(new HashedEntry(hash, new ApiKeyIdentity(
                    entry.name(), entry.tenant(), Set.copyOf(roles), true)));
        }
        // Only SHA-256 hashes and non-secret identity metadata are retained.
        this.entries = List.copyOf(loaded);
    }

    private static void addLegacy(List<HashedEntry> loaded, Set<String> keyHashes, String key, String name) {
        if (key == null) {
            return;
        }
        byte[] hash = hash(key);
        keyHashes.add(hex(hash));
        loaded.add(new HashedEntry(hash, new ApiKeyIdentity(name, "default", Set.of(ApiRole.ADMIN), true)));
    }

    private static List<ConfigEntry> loadConfigured(ApiKeysProperties apiKeys) {
        String json = apiKeys == null ? "" : apiKeys.json();
        String filePath = apiKeys == null ? "" : apiKeys.filePath();
        boolean hasJson = json != null && !json.isBlank();
        boolean hasFile = filePath != null && !filePath.isBlank();
        if (hasJson && hasFile) {
            throw new IllegalStateException(
                    "Only one of RAG_API_KEYS or RAG_API_KEYS_FILE may be set.");
        }
        if (!hasJson && !hasFile) {
            return List.of();
        }
        String content;
        if (hasFile) {
            try {
                content = Files.readString(Path.of(filePath), StandardCharsets.UTF_8);
            } catch (Exception ex) {
                throw new IllegalStateException(
                        "RAG_API_KEYS_FILE could not be read or does not exist.", ex);
            }
        } else {
            content = json;
        }
        ObjectMapper mapper = new ObjectMapper()
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        List<ConfigEntry> parsed;
        try {
            parsed = mapper.readValue(content, new TypeReference<List<ConfigEntry>>() {});
        } catch (Exception ex) {
            // No cause chained: parser messages can echo input content (key material).
            throw new IllegalStateException("RAG_API_KEYS contains malformed JSON.");
        }
        if (parsed == null || parsed.isEmpty() || parsed.size() > MAX_ENTRIES) {
            throw new IllegalStateException("RAG_API_KEYS must contain between 1 and 256 entries.");
        }
        return parsed;
    }

    private static void validateConfigured(ConfigEntry entry, Set<String> names, Set<String> keyHashes) {
        if (entry == null || entry.name() == null || !NAME_PATTERN.matcher(entry.name()).matches()) {
            throw new IllegalStateException("Invalid API key entry name in RAG_API_KEYS.");
        }
        if (!names.add(entry.name())) {
            throw new IllegalStateException("Duplicate API key name in RAG_API_KEYS.");
        }
        if (entry.tenant() == null || !TENANT_PATTERN.matcher(entry.tenant()).matches()) {
            throw new IllegalStateException("Invalid tenant in RAG_API_KEYS entry.");
        }
        validateKey(entry.key());
        if (keyHashes.contains(hex(hash(entry.key())))) {
            throw new IllegalStateException("Duplicate API key in RAG_API_KEYS.");
        }
        if (entry.roles() == null || entry.roles().isEmpty()) {
            throw new IllegalStateException("RAG_API_KEYS entry must define at least one role.");
        }
    }

    private static void validateKey(String key) {
        if (key == null || key.length() < 32 || key.length() > 256) {
            throw new IllegalStateException("Invalid API key in RAG_API_KEYS entry.");
        }
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c)) {
                throw new IllegalStateException("Invalid API key in RAG_API_KEYS entry.");
            }
        }
    }

    public boolean hasAnyKey() {
        return !entries.isEmpty();
    }

    public Optional<ApiKeyIdentity> authenticate(String presentedKey) {
        byte[] candidate = hash(presentedKey == null ? "" : presentedKey);
        ApiKeyIdentity matched = null;
        for (HashedEntry entry : entries) {
            // Constant-time comparison over every entry; never short-circuit.
            if (MessageDigest.isEqual(candidate, entry.hash())) {
                matched = entry.identity();
            }
        }
        return presentedKey == null || presentedKey.isEmpty() ? Optional.empty() : Optional.ofNullable(matched);
    }

    public ApiKeyIdentity localAnonymous() {
        return ApiKeyIdentity.localAnonymous();
    }

    @Override
    public String toString() {
        return "ApiKeyRegistry[count=" + entries.size() + "]";
    }

    private static byte[] hash(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static String hex(byte[] hash) {
        return java.util.HexFormat.of().formatHex(hash);
    }
}
