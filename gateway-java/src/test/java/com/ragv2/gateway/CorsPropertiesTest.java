package com.ragv2.gateway;

import com.ragv2.gateway.config.CorsProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CorsPropertiesTest {
    @EnableConfigurationProperties(CorsProperties.class)
    static class CorsBindingConfig {
    }
    @Test
    void blankOrNullOriginsYieldEmptySet() {
        assertThat(new CorsProperties(null, 600).allowedOriginSet()).isEmpty();
        assertThat(new CorsProperties("", 600).allowedOriginSet()).isEmpty();
        assertThat(new CorsProperties("   ", 0).allowedOriginSet()).isEmpty();
        assertThat(new CorsProperties("", 600).allowsOrigin("http://localhost:3000")).isFalse();
    }

    @Test
    void validOriginsAreTrimmedNormalizedLowercaseAndDedupedPreservingExplicitPorts() {
        CorsProperties properties = new CorsProperties(
                " HTTP://LocalHost:3000 , https://APP.Example , http://localhost:3000, http://example.com, http://[2001:DB8::1]:8080 ",
                600
        );
        assertThat(properties.allowedOriginSet()).containsExactly(
                "http://localhost:3000",
                "https://app.example",
                "http://example.com",
                "http://[2001:db8::1]:8080"
        );
        assertThat(properties.allowsOrigin("http://localhost:3000")).isTrue();
        assertThat(properties.allowsOrigin("  HTTPS://APP.EXAMPLE  ")).isTrue();
        assertThat(properties.allowsOrigin("http://example.com:80")).isFalse();
        assertThat(properties.allowsOrigin("http://example.com:443")).isFalse();
        assertThat(properties.allowsOrigin("http://evil.example")).isFalse();
        assertThat(properties.allowsOrigin(null)).isFalse();
        assertThat(properties.allowsOrigin("  ")).isFalse();
    }

    @Test
    void ipv6LiteralOriginsAreSupportedAndBracketsValidated() {
        CorsProperties properties = new CorsProperties("http://[::1]:3000,https://[::1]", 600);
        assertThat(properties.allowedOriginSet()).containsExactly("http://[::1]:3000", "https://[::1]");
        assertThat(properties.allowsOrigin("HTTP://[::1]:3000")).isTrue();

        for (String malformed : new String[]{
                "http://[::1",
                "http://::1]:3000",
                "http://[]:3000",
                "http://[::1]extra",
                "http://[zzzz::1]:3000",
                "http://::1:3000",
                "http://[::1]:",
                "http://[::1]:0",
                "http://[::1]:65536",
                "http://[:]",
                "http://[1::2::3]",
                "http://[1:2:3:4:5:6:7:8:9]"
        }) {
            assertThatThrownBy(() -> new CorsProperties(malformed, 600))
                    .as("malformed IPv6 origin %s", malformed)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void leadingZeroPortsAreNormalizedAndMatchAllowsOrigin() {
        CorsProperties properties = new CorsProperties(
                "http://example.com:03000,https://[::1]:00443,http://[::1]:00080", 600);
        assertThat(properties.allowedOriginSet()).containsExactly(
                "http://example.com:3000",
                "https://[::1]:443",
                "http://[::1]:80"
        );
        assertThat(properties.allowsOrigin("http://example.com:3000")).isTrue();
        assertThat(properties.allowsOrigin("http://example.com:03000")).isTrue();
        assertThat(properties.allowsOrigin("https://[::1]:443")).isTrue();
        assertThat(properties.allowsOrigin("https://[::1]:00443")).isTrue();
        for (String invalidPort : new String[]{
                "http://example.com:00000",
                "http://example.com:065536",
                "http://[::1]:000000",
                "http://[::1]:99999"
        }) {
            assertThatThrownBy(() -> new CorsProperties(invalidPort, 600))
                    .as("invalid port %s", invalidPort)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void invalidOriginsAreRejected() {
        for (String invalid : new String[]{
                "*",
                "http://*.example.com",
                "http://localhost:3000,",
                "http://localhost:3000,,https://app.example",
                ",http://localhost:3000",
                "ftp://example.com",
                "example.com",
                "//example.com",
                "http://",
                "http:///path",
                "http://example.com/",
                "http://example.com/path",
                "http://example.com?query=1",
                "http://example.com#fragment",
                "http://user:pass@example.com",
                "http://user@example.com",
                "http://exa mple.com",
                "http://example.com:abc",
                "http://example.com:0",
                "http://example.com:65536",
                "http://example.com:80:80",
                "http://example.com\u0000",
                "http://example.com\n",
                " http://local host "
        }) {
            assertThatThrownBy(() -> new CorsProperties(invalid, 600))
                    .as("invalid origin %s", invalid)
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void maxAgeBoundsAreInclusiveAndOutsideRangeRejected() {
        assertThat(new CorsProperties("", 0).maxAgeSeconds()).isZero();
        assertThat(new CorsProperties("", 86400).maxAgeSeconds()).isEqualTo(86400);
        assertThat(new CorsProperties("", 600).maxAgeSeconds()).isEqualTo(600);
        assertThatThrownBy(() -> new CorsProperties("", -1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new CorsProperties("", 86401)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void boundInvalidValuesFailContextStartupWithoutSilentDefault() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(CorsBindingConfig.class);
        for (String invalid : new String[]{"86401", "-1", "not-a-number"}) {
            runner.withPropertyValues("rag.cors.max-age-seconds=" + invalid)
                    .run(context -> assertThat(context).as("max-age-seconds=%s", invalid).hasFailed());
        }
        runner.withPropertyValues("rag.cors.allowed-origins=http://localhost:3000,,https://app.example")
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("rag.cors.max-age-seconds=0", "rag.cors.allowed-origins=")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(CorsProperties.class).maxAgeSeconds()).isZero();
                });
    }
}
