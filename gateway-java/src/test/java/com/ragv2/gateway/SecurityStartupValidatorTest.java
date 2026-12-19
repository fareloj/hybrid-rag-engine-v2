package com.ragv2.gateway;

import com.ragv2.gateway.config.ApiKeysProperties;
import com.ragv2.gateway.config.SecurityProperties;
import com.ragv2.gateway.config.SecurityStartupValidator;
import com.ragv2.gateway.security.ApiKeyRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecurityStartupValidatorTest {
    private static final String KEY = "multi-key-0123456789abcdef0123456789abcd";
    private static final String MULTI_JSON =
            "[{\"name\":\"alpha\",\"key\":\"" + KEY + "\",\"tenant\":\"tenant-a\",\"roles\":[\"admin\"]}]";

    private static ApiKeyRegistry registry(SecurityProperties security, boolean multi) {
        return new ApiKeyRegistry(new ApiKeysProperties(multi ? MULTI_JSON : "", ""), security);
    }

    private static SecurityProperties props(String mode, String exposure) {
        return new SecurityProperties(mode, null, null, exposure, null);
    }

    @Test
    void apiKeyModeWithoutAnyKeyFailsWithLegacyMessage() {
        SecurityProperties security = props("api_key", "local");
        assertThatThrownBy(() -> new SecurityStartupValidator(security, registry(security, false)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("RAG_API_KEY is required when RAG_AUTH_MODE=api_key.");
    }

    @Test
    void publicAutoWithoutAnyKeyFailsWithLegacyMessage() {
        SecurityProperties security = props("auto", "public");
        assertThatThrownBy(() -> new SecurityStartupValidator(security, registry(security, false)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("RAG_API_KEY is required when RAG_EXPOSURE=public. "
                        + "Set RAG_EXPOSURE=local only for loopback-only development.");
    }

    @Test
    void publicAutoWithMultiKeyOnlyPasses() {
        SecurityProperties security = props("auto", "public");
        assertThatCode(() -> new SecurityStartupValidator(security, registry(security, true)))
                .doesNotThrowAnyException();
    }

    @Test
    void apiKeyModeWithMultiKeyOnlyPasses() {
        SecurityProperties security = props("api_key", "local");
        assertThatCode(() -> new SecurityStartupValidator(security, registry(security, true)))
                .doesNotThrowAnyException();
    }

    @Test
    void localAutoWithoutKeysPassesOpenLocal() {
        SecurityProperties security = props("auto", "local");
        assertThatCode(() -> new SecurityStartupValidator(security, registry(security, false)))
                .doesNotThrowAnyException();
    }

    @Test
    void localAutoWithMultiKeyPasses() {
        SecurityProperties security = props("auto", "local");
        assertThatCode(() -> new SecurityStartupValidator(security, registry(security, true)))
                .doesNotThrowAnyException();
    }

    @Test
    void offModeWithoutKeysPassesEvenPublic() {
        SecurityProperties security = props("off", "public");
        assertThatCode(() -> new SecurityStartupValidator(security, registry(security, false)))
                .doesNotThrowAnyException();
    }
}
