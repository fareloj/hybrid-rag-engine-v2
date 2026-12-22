package com.ragv2.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.config.LimitsProperties;
import com.ragv2.gateway.controller.AuthFilter;
import com.ragv2.gateway.controller.RateLimitService;
import com.ragv2.gateway.security.ApiKeyIdentity;
import com.ragv2.gateway.security.ApiRole;
import com.ragv2.gateway.service.GatewayMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class RateLimitServiceTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static LimitsProperties limits(int query, int ingest, int authFail) {
        return new LimitsProperties(4000, 65536, 22020096, 100, 1, query, ingest, authFail);
    }

    private static boolean runFilter(RateLimitService service, MockHttpServletRequest request) throws Exception {
        AtomicBoolean called = new AtomicBoolean(false);
        FilterChain chain = (req, res) -> called.set(true);
        service.doFilter(request, new MockHttpServletResponse(), chain);
        return called.get();
    }

    private static MockHttpServletRequest queryRequest(String keyName) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/query");
        request.setRemoteAddr("198.51.100.10");
        request.setAttribute(AuthFilter.IDENTITY_ATTRIBUTE,
                new ApiKeyIdentity(keyName, "tenant-a", Set.of(ApiRole.QUERY), true));
        return request;
    }

    @Test
    void authenticatedKeysHaveIndependentBuckets() throws Exception {
        RateLimitService service = new RateLimitService(limits(2, 10, 30), MAPPER);
        assertThat(runFilter(service, queryRequest("key-alpha"))).isTrue();
        assertThat(runFilter(service, queryRequest("key-alpha"))).isTrue();
        assertThat(runFilter(service, queryRequest("key-alpha"))).isFalse();
        // Different authenticated key from same IP still has its full quota.
        assertThat(runFilter(service, queryRequest("key-bravo"))).isTrue();
        assertThat(runFilter(service, queryRequest("key-bravo"))).isTrue();
    }

    @Test
    void unauthenticatedRequestsSharePerIpBucket() throws Exception {
        RateLimitService service = new RateLimitService(limits(1, 10, 30), MAPPER);
        MockHttpServletRequest first = new MockHttpServletRequest("POST", "/v1/query");
        first.setRemoteAddr("198.51.100.20");
        MockHttpServletRequest second = new MockHttpServletRequest("POST", "/v1/query");
        second.setRemoteAddr("198.51.100.20");
        assertThat(runFilter(service, first)).isTrue();
        assertThat(runFilter(service, second)).isFalse();
    }

    @Test
    void ingestJobsShareIngestBucketWithSyncIngestIncludingReplays() throws Exception {
        // The rate-limit filter runs before the controller sees an idempotent
        // replay, so replays consume ingest tokens just like new submissions.
        RateLimitService service = new RateLimitService(limits(10, 2, 30), MAPPER);
        java.util.function.Supplier<MockHttpServletRequest> ingestRequest = () -> {
            MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/ingest");
            request.setAttribute(AuthFilter.IDENTITY_ATTRIBUTE,
                    new ApiKeyIdentity("key-alpha", "tenant-a", Set.of(ApiRole.INGEST), true));
            return request;
        };
        java.util.function.Supplier<MockHttpServletRequest> jobsRequest = () -> {
            MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/ingest/jobs");
            request.setAttribute(AuthFilter.IDENTITY_ATTRIBUTE,
                    new ApiKeyIdentity("key-alpha", "tenant-a", Set.of(ApiRole.INGEST), true));
            return request;
        };

        assertThat(runFilter(service, ingestRequest.get())).isTrue();
        assertThat(runFilter(service, jobsRequest.get())).isTrue();
        // A replay submission is a new HTTP request and is denied once the shared bucket is empty.
        assertThat(runFilter(service, jobsRequest.get())).isFalse();
    }

    @Test
    void zeroQueryAndIngestLimitsDisableRateLimitingWithoutBucketsOrRejectionMetrics() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        GatewayMetrics metrics = new GatewayMetrics(registry, null);
        RateLimitService service = new RateLimitService(
                limits(0, 0, 30),
                MAPPER,
                () -> {
                    throw new AssertionError("zero-limit path must not create or touch a bucket");
                },
                metrics
        );
        for (int i = 0; i < 100; i++) {
            assertThat(runFilter(service, queryRequest("key-unlimited"))).isTrue();
            MockHttpServletRequest ingest = new MockHttpServletRequest("POST", "/v1/ingest");
            ingest.setAttribute(AuthFilter.IDENTITY_ATTRIBUTE,
                    new ApiKeyIdentity("key-unlimited", "tenant-a", Set.of(ApiRole.INGEST), true));
            assertThat(runFilter(service, ingest)).isTrue();
        }
        assertThat(registry.find("rag.rate.limit.rejections").counters()).isEmpty();
    }

    @Test
    void futureEndpointCategoriesAreMapped() throws Exception {
        RateLimitService service = new RateLimitService(limits(1, 1, 30), MAPPER);

        MockHttpServletRequest jobs = new MockHttpServletRequest("POST", "/v1/ingest/jobs");
        jobs.setAttribute(AuthFilter.IDENTITY_ATTRIBUTE,
                new ApiKeyIdentity("key-alpha", "tenant-a", Set.of(ApiRole.INGEST), true));
        MockHttpServletRequest jobsAgain = new MockHttpServletRequest("POST", "/v1/ingest/jobs");
        jobsAgain.setAttribute(AuthFilter.IDENTITY_ATTRIBUTE,
                new ApiKeyIdentity("key-alpha", "tenant-a", Set.of(ApiRole.INGEST), true));
        assertThat(runFilter(service, jobs)).isTrue();
        assertThat(runFilter(service, jobsAgain)).isFalse();

        for (String path : new String[]{"/v1/embeddings", "/v1/chat/completions"}) {
            RateLimitService fresh = new RateLimitService(limits(1, 10, 30), MAPPER);
            MockHttpServletRequest first = new MockHttpServletRequest("POST", path);
            first.setAttribute(AuthFilter.IDENTITY_ATTRIBUTE,
                    new ApiKeyIdentity("key-alpha", "tenant-a", Set.of(ApiRole.QUERY), true));
            MockHttpServletRequest second = new MockHttpServletRequest("POST", path);
            second.setAttribute(AuthFilter.IDENTITY_ATTRIBUTE,
                    new ApiKeyIdentity("key-alpha", "tenant-a", Set.of(ApiRole.QUERY), true));
            assertThat(runFilter(fresh, first)).as(path).isTrue();
            assertThat(runFilter(fresh, second)).as(path).isFalse();
        }
    }
}
