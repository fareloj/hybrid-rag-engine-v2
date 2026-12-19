package com.ragv2.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.config.MetricsProperties;
import com.ragv2.gateway.controller.MetricsTokenFilter;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class MetricsTokenFilterTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String TOKEN = "test-metrics-token-1234567";

    private record Outcome(boolean chained, MockHttpServletResponse response) {}

    private static Outcome run(MetricsTokenFilter filter, String authorization, String uri) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        if (authorization != null) {
            request.addHeader("Authorization", authorization);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chained = new AtomicBoolean(false);
        FilterChain chain = (req, res) -> chained.set(true);
        filter.doFilter(request, response, chain);
        return new Outcome(chained.get(), response);
    }

    private static MetricsTokenFilter filter(boolean enabled, String token) {
        return new MetricsTokenFilter(new MetricsProperties(enabled, token), MAPPER);
    }

    @Test
    void disabledMetricsSkipFilterAndPassThrough() throws Exception {
        Outcome outcome = run(filter(false, TOKEN), null, "/metrics");
        assertThat(outcome.chained()).isTrue();
    }

    @Test
    void blankTokenPassesThrough() throws Exception {
        Outcome outcome = run(filter(true, ""), null, "/metrics");
        assertThat(outcome.chained()).isTrue();
    }

    @Test
    void correctBearerTokenPasses() throws Exception {
        assertThat(run(filter(true, TOKEN), "Bearer " + TOKEN, "/metrics").chained()).isTrue();
        assertThat(run(filter(true, TOKEN), "bearer " + TOKEN, "/metrics").chained()).isTrue();
    }

    @Test
    void missingOrWrongTokenReturnsProblemDetails401WithoutLeakingToken() throws Exception {
        for (String header : new String[]{null, "Bearer wrong-token-value-0000", "Basic " + TOKEN, TOKEN}) {
            Outcome outcome = run(filter(true, TOKEN), header, "/metrics");
            assertThat(outcome.chained()).as("header=%s", header).isFalse();
            assertThat(outcome.response().getStatus()).isEqualTo(401);
            assertThat(outcome.response().getHeader("WWW-Authenticate"))
                    .isEqualTo("Bearer realm=\"ragv2-metrics\"");
            String body = outcome.response().getContentAsString();
            assertThat(body).contains("\"unauthorized\"").contains("Authentication required.");
            assertThat(body).doesNotContain(TOKEN);
        }
    }

    @Test
    void nonMetricsPathsAreNotProtectedByMetricsToken() throws Exception {
        assertThat(run(filter(true, TOKEN), null, "/v1/health").chained()).isTrue();
        assertThat(run(filter(true, TOKEN), null, "/").chained()).isTrue();
    }

    @Test
    void canonicalMetricsVariantsRequireTokenAndAcceptValidToken() throws Exception {
        String[] variants = {
                "/metrics;foo=1",
                "/metrics;a=b",
                "/%6detrics",
                "/%6Detrics",
                "/metrics%3bfoo=1",
                "/metrics%3Bfoo=1",
                "/%6d%65trics",
                "/metrics;"
        };
        for (String uri : variants) {
            Outcome rejected = run(filter(true, TOKEN), null, uri);
            assertThat(rejected.chained()).as("uri=%s without token must be rejected", uri).isFalse();
            assertThat(rejected.response().getStatus()).as("uri=%s", uri).isEqualTo(401);
            assertThat(rejected.response().getContentAsString())
                    .as("uri=%s", uri)
                    .contains("\"unauthorized\"")
                    .doesNotContain(TOKEN);

            Outcome wrong = run(filter(true, TOKEN), "Bearer wrong-token-value-0000", uri);
            assertThat(wrong.chained()).as("uri=%s wrong token", uri).isFalse();
            assertThat(wrong.response().getStatus()).isEqualTo(401);

            Outcome accepted = run(filter(true, TOKEN), "Bearer " + TOKEN, uri);
            assertThat(accepted.chained()).as("uri=%s valid token", uri).isTrue();
        }
    }

    @Test
    void contextPathCanonicalVariantsRequireToken() throws Exception {
        for (String uri : new String[]{"/ctx/metrics;foo=1", "/ctx/%6detrics", "/ctx/metrics%3bfoo=1"}) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
            request.setContextPath("/ctx");
            MockHttpServletResponse response = new MockHttpServletResponse();
            AtomicBoolean chained = new AtomicBoolean(false);
            filter(true, TOKEN).doFilter(request, response, (req, res) -> chained.set(true));
            assertThat(chained.get()).as("uri=%s", uri).isFalse();
            assertThat(response.getStatus()).as("uri=%s", uri).isEqualTo(401);
        }
    }

    @Test
    void contextPathIsStrippedBeforeMatchingMetrics() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/ctx/metrics");
        request.setContextPath("/ctx");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean chained = new AtomicBoolean(false);
        filter(true, TOKEN).doFilter(request, response, (req, res) -> chained.set(true));
        assertThat(chained.get()).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
    }
}
