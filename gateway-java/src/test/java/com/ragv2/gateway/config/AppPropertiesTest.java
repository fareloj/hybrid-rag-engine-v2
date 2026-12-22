package com.ragv2.gateway.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AppPropertiesTest {

    @Test
    void validValuesAndZeroChunkOverlapAreAccepted() {
        AppProperties props = new AppProperties(
                "http://ai", "http://rust", 800, 0, 20L * 1024 * 1024, 1000);
        assertThat(props.chunkSize()).isEqualTo(800);
        assertThat(props.chunkOverlap()).isZero();
        assertThat(props.maxFileBytes()).isEqualTo(20L * 1024 * 1024);
        assertThat(props.maxChunksPerDoc()).isEqualTo(1000);
    }

    @Test
    void blankUrlsKeepDefaultFallback() {
        AppProperties props = new AppProperties(null, "  ", 800, 120, 1024L);
        assertThat(props.aiPythonUrl()).isEqualTo("http://localhost:8001");
        assertThat(props.engineRustUrl()).isEqualTo("http://localhost:8002");
    }

    @Test
    void invalidNumericValuesFailInsteadOfFallingBack() {
        assertThatThrownBy(() -> new AppProperties("http://ai", "http://rust", 0, 120, 1024L, 1000))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("chunk-size");
        assertThatThrownBy(() -> new AppProperties("http://ai", "http://rust", 800, -1, 1024L, 1000))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("chunk-overlap");
        assertThatThrownBy(() -> new AppProperties("http://ai", "http://rust", 800, 120, 0L, 1000))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-file-bytes");
        assertThatThrownBy(() -> new AppProperties("http://ai", "http://rust", 800, 120, 1024L, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-chunks-per-doc");
    }
}
