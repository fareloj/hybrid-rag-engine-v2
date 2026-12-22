package com.ragv2.gateway;

import com.ragv2.gateway.config.ApiKeysProperties;
import com.ragv2.gateway.config.LimitsProperties;
import com.ragv2.gateway.config.SecurityProperties;
import com.ragv2.gateway.config.SecurityStartupValidator;
import com.ragv2.gateway.security.ApiKeyRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(OutputCaptureExtension.class)
class SecurityPropertiesTest {
    private static final String VALID_KEY = "0123456789abcdef0123456789abcdef"; // 32 chars

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({SecurityProperties.class, ApiKeysProperties.class})
    static class SecurityConfig {
        @Bean
        ApiKeyRegistry apiKeyRegistry(ApiKeysProperties apiKeys, SecurityProperties security) {
            return new ApiKeyRegistry(apiKeys, security);
        }

        @Bean
        SecurityStartupValidator securityStartupValidator(SecurityProperties security, ApiKeyRegistry registry) {
            return new SecurityStartupValidator(security, registry);
        }
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(SecurityConfig.class);

    @Test
    void publicExposureWithoutKeyFailsStartupByDefault() {
        runner.run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class);
        });
    }

    @Test
    void gatewayApplicationAbortsStartupWhenPublicWithoutKey() {
        SpringApplication application = new SpringApplication(GatewayApplication.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        application.setBannerMode(Banner.Mode.OFF);
        assertThatThrownBy(() -> application.run(
                "--spring.datasource.url=jdbc:h2:mem:startup_fail_closed_test;DB_CLOSE_DELAY=-1",
                "--rag.metrics.token=test-metrics-token-123",
                "--logging.level.root=OFF",
                "--spring.main.register-shutdown-hook=false"
        ))
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .hasRootCauseMessage(
                        "RAG_API_KEY is required when RAG_EXPOSURE=public. "
                                + "Set RAG_EXPOSURE=local only for loopback-only development."
                );
    }

    @Test
    void publicExposureWithShortKeyFailsStartup() {
        runner.withPropertyValues(
                "rag.security.exposure=public",
                "rag.security.api-key=short-key"
        ).run(context -> assertThat(context).hasFailed());
    }

    @Test
    void publicExposureWithWhitespaceKeyFailsStartup() {
        runner.withPropertyValues(
                "rag.security.exposure=public",
                "rag.security.api-key=" + " ".repeat(40)
        ).run(context -> assertThat(context).hasFailed());

        runner.withPropertyValues(
                "rag.security.exposure=public",
                "rag.security.api-key=" + "a".repeat(15) + " " + "b".repeat(16)
        ).run(context -> assertThat(context).hasFailed());
    }

    @Test
    void publicExposureWithValidKeyStartsAndRequiresAuth() {
        runner.withPropertyValues(
                "rag.security.exposure=public",
                "rag.security.api-key=" + VALID_KEY
        ).run(context -> {
            assertThat(context).hasNotFailed();
            SecurityProperties props = context.getBean(SecurityProperties.class);
            assertThat(props.isLocalExposure()).isFalse();
            assertThat(props.isAuthRequired(props.hasAnyKey())).isTrue();
            assertThat(props.effectiveAuthMode()).isEqualTo("auto");
        });
    }

    @Test
    void apiKeyModeWithoutKeyFailsStartupEvenLocally() {
        runner.withPropertyValues(
                "rag.security.exposure=local",
                "rag.security.auth-mode=api_key"
        ).run(context -> assertThat(context).hasFailed());
    }

    @Test
    void apiKeyModeWithValidKeyStartsAndRequiresAuth() {
        runner.withPropertyValues(
                "rag.security.exposure=local",
                "rag.security.auth-mode=api_key",
                "rag.security.api-key=" + VALID_KEY
        ).run(context -> {
            assertThat(context).hasNotFailed();
            SecurityProperties props = context.getBean(SecurityProperties.class);
            assertThat(props.isAuthRequired(props.hasAnyKey())).isTrue();
        });
    }

    @Test
    void loopbackExposuresAreLocalAndNeedNoKeyInAutoMode() {
        for (String exposure : new String[]{"127.0.0.1", "localhost", "::1", "[::1]", " 127.0.0.1 "}) {
            runner.withPropertyValues("rag.security.exposure=" + exposure).run(context -> {
                assertThat(context).as("exposure=%s", exposure).hasNotFailed();
                SecurityProperties props = context.getBean(SecurityProperties.class);
                assertThat(props.isLocalExposure()).as("exposure=%s", exposure).isTrue();
                assertThat(props.isAuthRequired(false)).as("exposure=%s", exposure).isFalse();
                assertThat(props.isAuthRequired(true)).as("exposure=%s", exposure).isTrue();
            });
        }
    }

    @Test
    void localWithAnyKeyRequiresAuth() {
        runner.withPropertyValues(
                "rag.security.exposure=localhost",
                "rag.security.api-key=" + VALID_KEY
        ).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(SecurityProperties.class).isAuthRequired(true)).isTrue();
        });

        runner.withPropertyValues(
                "rag.security.exposure=127.0.0.1",
                "rag.security.api-key-previous=" + VALID_KEY
        ).run(context -> {
            assertThat(context).hasNotFailed();
            SecurityProperties props = context.getBean(SecurityProperties.class);
            assertThat(props.hasAnyKey()).isTrue();
            assertThat(props.isAuthRequired(props.hasAnyKey())).isTrue();
        });
    }

    @Test
    void nonLoopbackExposureFailsClosedLikePublic() {
        runner.withPropertyValues("rag.security.exposure=0.0.0.0")
                .run(context -> assertThat(context).hasFailed());

        runner.withPropertyValues(
                "rag.security.exposure=0.0.0.0",
                "rag.security.api-key=" + VALID_KEY
        ).run(context -> {
            assertThat(context).hasNotFailed();
            SecurityProperties props = context.getBean(SecurityProperties.class);
            assertThat(props.isLocalExposure()).isFalse();
            assertThat(props.isAuthRequired(props.hasAnyKey())).isTrue();
        });
    }

    @Test
    void explicitOffStartsWithoutKeyInPublicAndLogsWarning(CapturedOutput output) {
        SecurityProperties props = new SecurityProperties("off", null, null, "public", null);

        assertThat(props.isAuthRequired(false)).isFalse();
        assertThat(props.isAuthRequired(true)).isFalse();
        assertThat(props.isAuthDisabled()).isTrue();
        assertThat(output.getAll()).contains("RAG_AUTH_MODE=off");
    }

    @Test
    void invalidAuthModeFailsStartup() {
        runner.withPropertyValues(
                "rag.security.exposure=local",
                "rag.security.auth-mode=invalid"
        ).run(context -> assertThat(context).hasFailed());
    }

    @Test
    void invalidPreviousKeyFailsStartup() {
        runner.withPropertyValues(
                "rag.security.exposure=local",
                "rag.security.api-key=" + VALID_KEY,
                "rag.security.api-key-previous=too-short"
        ).run(context -> assertThat(context).hasFailed());
    }

    @Test
    void keyLengthBoundariesAndCharactersAreValidated() {
        assertThat(new SecurityProperties("api_key", "a".repeat(32), null, "local", null).isAuthRequired(true)).isTrue();
        assertThat(new SecurityProperties("api_key", "a".repeat(256), null, "local", null).isAuthRequired(true)).isTrue();

        for (String invalid : new String[]{
                "a".repeat(31),
                "a".repeat(257),
                "a".repeat(16) + " " + "b".repeat(15),
                "a".repeat(16) + "\n" + "b".repeat(15),
                "a".repeat(16) + "\t" + "b".repeat(15),
                "a".repeat(16) + "\u0000" + "b".repeat(15),
                " ".repeat(32)
        }) {
            assertThatThrownBy(() -> new SecurityProperties("api_key", invalid, null, "local", null))
                    .as("key=%s", invalid.replace("\n", "\\n").replace("\t", "\\t").replace("\u0000", "\\0"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        assertThatThrownBy(() -> new SecurityProperties("api_key", VALID_KEY, "short", "local", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void defaultAndCustomAllowedHostsAreParsed() {
        SecurityProperties defaults = new SecurityProperties("auto", null, null, "local", null);
        assertThat(defaults.allowedHostSet()).containsExactlyInAnyOrder(
                "localhost", "127.0.0.1", "[::1]", "gateway-java", "host.docker.internal"
        );

        SecurityProperties custom = new SecurityProperties("auto", null, null, "local", " Example.COM , localhost ,, ");
        assertThat(custom.allowedHostSet()).containsExactlyInAnyOrder("example.com", "localhost");
    }

    @Test
    void limitsPropertiesHaveSafeDefaultsAndBinding() {
        LimitsProperties defaults = new LimitsProperties();
        assertThat(defaults.maxQueryChars()).isEqualTo(4000);
        assertThat(defaults.maxJsonBytes()).isEqualTo(65536);
        assertThat(defaults.maxIngestJsonBytes()).isEqualTo(22020096);
        assertThat(defaults.maxDocIds()).isEqualTo(100);
        assertThat(defaults.maxConcurrentIngests()).isEqualTo(1);
        assertThat(defaults.rateLimitQueryPerMinute()).isEqualTo(60);
        assertThat(defaults.rateLimitIngestPerMinute()).isEqualTo(10);
        assertThat(defaults.rateLimitAuthFailuresPerMinute()).isEqualTo(30);

        LimitsProperties explicit = new LimitsProperties(10, 20, 30, 40, 2, 3, 4, 5);
        assertThat(explicit.maxQueryChars()).isEqualTo(10);
        assertThat(explicit.maxJsonBytes()).isEqualTo(20);
        assertThat(explicit.maxIngestJsonBytes()).isEqualTo(30);
        assertThat(explicit.maxDocIds()).isEqualTo(40);
        assertThat(explicit.maxConcurrentIngests()).isEqualTo(2);
        assertThat(explicit.rateLimitQueryPerMinute()).isEqualTo(3);
        assertThat(explicit.rateLimitIngestPerMinute()).isEqualTo(4);
        assertThat(explicit.rateLimitAuthFailuresPerMinute()).isEqualTo(5);

        assertThatThrownBy(() -> new LimitsProperties(0, -1, 0, 0, 0, 0, 0, 0))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
