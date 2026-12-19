package com.ragv2.gateway;

import com.ragv2.gateway.controller.RequestPaths;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

class RequestPathsTest {
    private static String canonical(String uri) {
        return RequestPaths.path(new MockHttpServletRequest("GET", uri));
    }

    private static String canonicalWithContext(String uri, String contextPath) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        request.setContextPath(contextPath);
        return RequestPaths.path(request);
    }

    @Test
    void plainPathsAreUnchanged() {
        assertThat(canonical("/metrics")).isEqualTo("/metrics");
        assertThat(canonical("/v1/documents")).isEqualTo("/v1/documents");
        assertThat(canonical("/")).isEqualTo("/");
        assertThat(canonical("/v1/health")).isEqualTo("/v1/health");
    }

    @Test
    void matrixParametersAreStripped() {
        assertThat(canonical("/metrics;foo=1")).isEqualTo("/metrics");
        assertThat(canonical("/metrics;a=b")).isEqualTo("/metrics");
        assertThat(canonical("/v1;/documents")).isEqualTo("/v1/documents");
        assertThat(canonical("/v1/documents;foo=1")).isEqualTo("/v1/documents");
        assertThat(canonical("/%61pi/documents;x=y")).isEqualTo("/api/documents");
    }

    @Test
    void percentEncodedPathsAreDecoded() {
        assertThat(canonical("/%6detrics")).isEqualTo("/metrics");
        assertThat(canonical("/%6Detrics")).isEqualTo("/metrics");
        assertThat(canonical("/%76%31/documents")).isEqualTo("/v1/documents");
        assertThat(canonical("/%61pi/documents")).isEqualTo("/api/documents");
        assertThat(canonical("/v1/%71uery")).isEqualTo("/v1/query");
    }

    @Test
    void encodedSemicolonsAreDecodedThenStripped() {
        assertThat(canonical("/metrics%3bfoo=1")).isEqualTo("/metrics");
        assertThat(canonical("/metrics%3Bfoo=1")).isEqualTo("/metrics");
        assertThat(canonical("/v1%3bfoo/documents")).isEqualTo("/v1/documents");
    }

    @Test
    void contextPathIsHandledWithEncodingAndMatrixVariants() {
        assertThat(canonicalWithContext("/ctx/metrics", "/ctx")).isEqualTo("/metrics");
        assertThat(canonicalWithContext("/ctx/metrics;foo=1", "/ctx")).isEqualTo("/metrics");
        assertThat(canonicalWithContext("/ctx/%6detrics", "/ctx")).isEqualTo("/metrics");
        assertThat(canonicalWithContext("/ctx/%76%31/documents", "/ctx")).isEqualTo("/v1/documents");
    }

    @Test
    void nullAndEmptyRequestsAreSafe() {
        assertThat(RequestPaths.path(null)).isEmpty();
        // UrlPathHelper normalizes an empty lookup path to the root path.
        assertThat(canonical("")).isEqualTo("/");
    }
}
