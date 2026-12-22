package com.ragv2.gateway.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LimitsPropertiesTest {

    @Test
    void noArgConstructorUsesDocumentedDefaults() {
        LimitsProperties defaults = new LimitsProperties();
        assertThat(defaults.maxQueryChars()).isEqualTo(4000);
        assertThat(defaults.maxJsonBytes()).isEqualTo(65536);
        assertThat(defaults.maxIngestJsonBytes()).isEqualTo(22020096);
        assertThat(defaults.maxDocIds()).isEqualTo(100);
        assertThat(defaults.maxConcurrentIngests()).isEqualTo(1);
        assertThat(defaults.rateLimitQueryPerMinute()).isEqualTo(60);
        assertThat(defaults.rateLimitIngestPerMinute()).isEqualTo(10);
        assertThat(defaults.rateLimitAuthFailuresPerMinute()).isEqualTo(30);
    }

    @Test
    void zeroRateLimitsDisableOnlyQueryAndIngest() {
        LimitsProperties unlimited = new LimitsProperties(4000, 65536, 22020096, 100, 1, 0, 0, 30);
        assertThat(unlimited.rateLimitQueryPerMinute()).isZero();
        assertThat(unlimited.rateLimitIngestPerMinute()).isZero();
        assertThat(unlimited.rateLimitAuthFailuresPerMinute()).isEqualTo(30);

        assertThatThrownBy(() -> new LimitsProperties(4000, 65536, 22020096, 100, 1, 60, 10, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("auth-failures");
    }

    @Test
    void invalidNumericLimitsFailInsteadOfFallingBack() {
        assertThatThrownBy(() -> new LimitsProperties(0, 65536, 22020096, 100, 1, 60, 10, 30))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-query-chars");
        assertThatThrownBy(() -> new LimitsProperties(4000, 0, 22020096, 100, 1, 60, 10, 30))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-json-bytes");
        assertThatThrownBy(() -> new LimitsProperties(4000, 65536, 0, 100, 1, 60, 10, 30))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-ingest-json-bytes");
        assertThatThrownBy(() -> new LimitsProperties(4000, 65536, 22020096, 0, 1, 60, 10, 30))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-doc-ids");
        assertThatThrownBy(() -> new LimitsProperties(4000, 65536, 22020096, 100, 0, 60, 10, 30))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-concurrent-ingests");
        assertThatThrownBy(() -> new LimitsProperties(4000, 65536, 22020096, 100, 1, -1, 10, 30))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("rate-limit-query");
        assertThatThrownBy(() -> new LimitsProperties(4000, 65536, 22020096, 100, 1, 60, -1, 30))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("rate-limit-ingest");
        assertThatThrownBy(() -> new LimitsProperties(4000, 65536, 22020096, 100, 1, 60, 10, -1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("auth-failures");
    }
}
