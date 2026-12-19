package com.ragv2.gateway;

import com.ragv2.gateway.config.MetricsProperties;
import com.ragv2.gateway.config.MetricsStartupValidator;
import com.ragv2.gateway.config.SecurityProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MetricsStartupValidatorTest {
    private static final String TOKEN = "test-metrics-token-1234567";

    private static SecurityProperties security(String exposure) {
        return new SecurityProperties("auto", null, null, exposure, null);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({MetricsProperties.class, SecurityProperties.class})
    static class MetricsConfig {
        @Bean
        MetricsStartupValidator metricsStartupValidator(MetricsProperties metrics, SecurityProperties security) {
            return new MetricsStartupValidator(metrics, security);
        }
    }

    @Test
    void publicEnabledWithoutTokenFailsWithExactMessage() {
        assertThatThrownBy(() -> new MetricsStartupValidator(
                new MetricsProperties(true, ""), security("public")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("RAG_METRICS_TOKEN is required when metrics are enabled "
                        + "and RAG_EXPOSURE is not local.");
    }

    @Test
    void publicEnabledWithTokenPasses() {
        assertThatCode(() -> new MetricsStartupValidator(
                new MetricsProperties(true, TOKEN), security("public")))
                .doesNotThrowAnyException();
    }

    @Test
    void localEnabledWithoutTokenPasses() {
        assertThatCode(() -> new MetricsStartupValidator(
                new MetricsProperties(true, ""), security("local")))
                .doesNotThrowAnyException();
        assertThatCode(() -> new MetricsStartupValidator(
                new MetricsProperties(true, null), security("127.0.0.1")))
                .doesNotThrowAnyException();
    }

    @Test
    void disabledPublicWithoutTokenPasses() {
        assertThatCode(() -> new MetricsStartupValidator(
                new MetricsProperties(false, ""), security("public")))
                .doesNotThrowAnyException();
    }

    @Test
    void nonLocalExposureVariantsAlsoRequireToken() {
        assertThatThrownBy(() -> new MetricsStartupValidator(
                new MetricsProperties(true, "   "), security("0.0.0.0")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void tokenBoundariesWhitespaceAndControlCharactersAreValidated() {
        assertThat(new MetricsProperties(true, null).token()).isEmpty();
        assertThat(new MetricsProperties(true, "a".repeat(16)).token()).hasSize(16);
        assertThat(new MetricsProperties(true, "a".repeat(256)).token()).hasSize(256);
        assertThat(new MetricsProperties(true, "  " + "a".repeat(16) + "  ").token())
                .isEqualTo("a".repeat(16));

        for (String invalid : new String[]{
                "a".repeat(15),
                "a".repeat(257),
                "a".repeat(8) + " " + "a".repeat(8),
                "a".repeat(8) + "\n" + "a".repeat(8),
                "a".repeat(8) + "\t" + "a".repeat(8),
                "a".repeat(8) + "\u0000" + "a".repeat(8)
        }) {
            assertThatThrownBy(() -> new MetricsProperties(true, invalid))
                    .as("token length=%d", invalid.length())
                    .isInstanceOf(IllegalArgumentException.class);
        }
        // Whitespace-only trims to blank (treated as absent, not a format error).
        assertThat(new MetricsProperties(true, "   ").token()).isEmpty();
    }

    @Test
    void tokenIsNeverExposedInToString() {
        MetricsProperties properties = new MetricsProperties(true, TOKEN);
        assertThat(properties.toString()).doesNotContain(TOKEN);
        assertThat(new MetricsProperties(true, "").toString()).doesNotContain(TOKEN);
    }

    @Test
    void springContextStartupMatrix() {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(MetricsConfig.class);

        runner.withPropertyValues(
                "rag.security.exposure=public",
                "rag.metrics.enabled=true",
                "rag.metrics.token="
        ).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseMessage(
                    "RAG_METRICS_TOKEN is required when metrics are enabled "
                            + "and RAG_EXPOSURE is not local.");
        });

        runner.withPropertyValues(
                "rag.security.exposure=public",
                "rag.metrics.enabled=true",
                "rag.metrics.token=" + TOKEN
        ).run(context -> assertThat(context).hasNotFailed());

        runner.withPropertyValues(
                "rag.security.exposure=local",
                "rag.metrics.enabled=true",
                "rag.metrics.token="
        ).run(context -> assertThat(context).hasNotFailed());

        runner.withPropertyValues(
                "rag.security.exposure=public",
                "rag.metrics.enabled=false",
                "rag.metrics.token="
        ).run(context -> assertThat(context).hasNotFailed());
    }
}
