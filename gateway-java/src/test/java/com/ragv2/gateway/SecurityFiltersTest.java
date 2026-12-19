package com.ragv2.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.config.ApiKeysProperties;
import com.ragv2.gateway.config.LimitsProperties;
import com.ragv2.gateway.config.SecurityProperties;
import com.ragv2.gateway.security.ApiKeyIdentity;
import com.ragv2.gateway.security.ApiKeyRegistry;
import com.ragv2.gateway.security.ApiRole;
import com.ragv2.gateway.controller.AuthFilter;
import com.ragv2.gateway.controller.JsonBodyLimitFilter;
import com.ragv2.gateway.controller.LocalExposureGuardFilter;
import com.ragv2.gateway.controller.ProblemDetails;
import com.ragv2.gateway.controller.RateLimitService;
import com.ragv2.gateway.controller.RequestContextFilter;
import com.ragv2.gateway.service.IngestConcurrencyGuard;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class SecurityFiltersTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String KEY_A = "a".repeat(40);
    private static final String KEY_B = "b".repeat(40);
    private static final String KEY_C = "c".repeat(40);

    private static LimitsProperties limits() {
        return new LimitsProperties(4000, 65536, 22020096, 100, 1, 60, 10, 30);
    }

    private static LimitsProperties limits(int query, int ingest, int authFail) {
        return new LimitsProperties(4000, 65536, 22020096, 100, 1, query, ingest, authFail);
    }

    private static SecurityProperties localNoKey() {
        return new SecurityProperties("auto", null, null, "local", null);
    }

    private static SecurityProperties localAllowedHosts(String hosts) {
        return new SecurityProperties("auto", null, null, "local", hosts);
    }

    private static SecurityProperties publicWithKey(String key) {
        return new SecurityProperties("auto", key, null, "public", null);
    }

    private record FilterRun(MockHttpServletRequest request, MockHttpServletResponse response, boolean chainCalled) {}

    private static FilterRun run(jakarta.servlet.Filter filter, MockHttpServletRequest request, MockHttpServletResponse response)
            throws Exception {
        AtomicBoolean called = new AtomicBoolean(false);
        FilterChain chain = (req, res) -> called.set(true);
        filter.doFilter(request, response, chain);
        return new FilterRun(request, response, called.get());
    }

    private static JsonNode body(MockHttpServletResponse response) throws Exception {
        return MAPPER.readTree(response.getContentAsString(StandardCharsets.UTF_8));
    }

    private static MockHttpServletRequest requestWithRequestId(String method, String path, String requestId) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setAttribute(ProblemDetails.REQUEST_ID_ATTRIBUTE, requestId);
        return request;
    }

    // --- RequestContextFilter ---

    @Test
    void requestContextEchoesValidRequestIdSetsSecurityHeadersAndMdc() throws Exception {
        RequestContextFilter filter = new RequestContextFilter();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/health");
        request.addHeader("X-Request-Id", "req_ABC-123.x");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> mdcInside = new AtomicReference<>();
        FilterChain chain = (req, res) -> mdcInside.set(MDC.get("request_id"));

        filter.doFilter(request, response, chain);

        assertThat(response.getHeader("X-Request-Id")).isEqualTo("req_ABC-123.x");
        assertThat(request.getAttribute(ProblemDetails.REQUEST_ID_ATTRIBUTE)).isEqualTo("req_ABC-123.x");
        assertThat(mdcInside.get()).isEqualTo("req_ABC-123.x");
        assertThat(MDC.get("request_id")).isNull();
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(response.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(response.getHeader("Referrer-Policy")).isEqualTo("no-referrer");
    }

    @Test
    void requestContextReplacesInvalidOrMissingRequestIdWithUuid() throws Exception {
        RequestContextFilter filter = new RequestContextFilter();

        for (String invalid : new String[]{null, "", "bad id!", "a".repeat(65), "two\nlines"}) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/health");
            if (invalid != null) {
                request.addHeader("X-Request-Id", invalid);
            }
            MockHttpServletResponse response = new MockHttpServletResponse();
            filter.doFilter(request, response, (req, res) -> {
            });
            String generated = response.getHeader("X-Request-Id");
            assertThat(generated).matches("[0-9a-fA-F-]{36}");
            assertThat(request.getAttribute(ProblemDetails.REQUEST_ID_ATTRIBUTE)).isEqualTo(generated);
        }
    }

    // --- JsonBodyLimitFilter ---

    @Test
    void jsonBodyLimitRejectsOversizedQueryJsonWith413Problem() throws Exception {
        LimitsProperties small = new LimitsProperties(4000, 10, 100, 100, 1, 60, 10, 30);
        JsonBodyLimitFilter filter = new JsonBodyLimitFilter(small, MAPPER);
        MockHttpServletRequest request = requestWithRequestId("POST", "/v1/query", "req-limit");
        request.setContentType("application/json; charset=UTF-8");
        request.setContent("{\"question\":\"012345678901234567890123456789\"}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();

        FilterRun result = run(filter, request, response);

        assertThat(result.chainCalled()).isFalse();
        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentType()).startsWith("application/problem+json");
        JsonNode json = body(response);
        assertThat(json.path("code").asText()).isEqualTo("payload_too_large");
        assertThat(json.path("status").asInt()).isEqualTo(413);
        assertThat(json.path("request_id").asText()).isEqualTo("req-limit");
        assertThat(json.path("instance").asText()).isEqualTo("/v1/query");
    }

    @Test
    void jsonBodyLimitAllowsUnderLimitAndPreservesBodyForDownstream() throws Exception {
        LimitsProperties limits = new LimitsProperties(4000, 64, 100, 100, 1, 60, 10, 30);
        JsonBodyLimitFilter filter = new JsonBodyLimitFilter(limits, MAPPER);
        String payload = "{\"question\":\"ok\"}";
        MockHttpServletRequest request = requestWithRequestId("POST", "/v1/query", "req-ok");
        request.setContentType("application/json");
        request.setContent(payload.getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> downstreamBody = new AtomicReference<>();
        FilterChain chain = (req, res) -> downstreamBody.set(
                new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
        );

        filter.doFilter(request, response, chain);

        assertThat(downstreamBody.get()).isEqualTo(payload);
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    void jsonBodyLimitUsesLargerIngestLimitOnlyForIngestJson() throws Exception {
        LimitsProperties limits = new LimitsProperties(4000, 10, 25, 100, 1, 60, 10, 30);
        JsonBodyLimitFilter filter = new JsonBodyLimitFilter(limits, MAPPER);

        MockHttpServletRequest ingestOk = requestWithRequestId("POST", "/v1/ingest", "req-ingest");
        ingestOk.setContentType("application/json");
        ingestOk.setContent("0123456789012345".getBytes(StandardCharsets.UTF_8)); // 16 bytes > 10, <= 25
        FilterRun okRun = run(filter, ingestOk, new MockHttpServletResponse());
        assertThat(okRun.chainCalled()).isTrue();

        MockHttpServletRequest ingestTooBig = requestWithRequestId("POST", "/v1/ingest", "req-ingest-big");
        ingestTooBig.setContentType("application/json");
        ingestTooBig.setContent("01234567890123456789012345".getBytes(StandardCharsets.UTF_8)); // 26 bytes > 25
        MockHttpServletResponse bigResponse = new MockHttpServletResponse();
        FilterRun bigRun = run(filter, ingestTooBig, bigResponse);
        assertThat(bigRun.chainCalled()).isFalse();
        assertThat(bigResponse.getStatus()).isEqualTo(413);
        assertThat(body(bigResponse).path("code").asText()).isEqualTo("payload_too_large");

        MockHttpServletRequest queryTooBig = requestWithRequestId("POST", "/v1/query", "req-query-big");
        queryTooBig.setContentType("application/json");
        queryTooBig.setContent("012345678901".getBytes(StandardCharsets.UTF_8)); // 12 bytes > 10
        FilterRun queryRun = run(filter, queryTooBig, new MockHttpServletResponse());
        assertThat(queryRun.chainCalled()).isFalse();
    }

    @Test
    void jsonBodyLimitUsesIngestLimitForIngestJobsJson() throws Exception {
        LimitsProperties limits = new LimitsProperties(4000, 10, 25, 100, 1, 60, 10, 30);
        JsonBodyLimitFilter filter = new JsonBodyLimitFilter(limits, MAPPER);

        MockHttpServletRequest jobsOk = requestWithRequestId("POST", "/v1/ingest/jobs", "req-jobs");
        jobsOk.setContentType("application/json");
        jobsOk.setContent("0123456789012345".getBytes(StandardCharsets.UTF_8)); // 16 bytes > 10, <= 25
        FilterRun okRun = run(filter, jobsOk, new MockHttpServletResponse());
        assertThat(okRun.chainCalled()).isTrue();

        MockHttpServletRequest jobsTooBig = requestWithRequestId("POST", "/v1/ingest/jobs", "req-jobs-big");
        jobsTooBig.setContentType("application/json");
        jobsTooBig.setContent("01234567890123456789012345".getBytes(StandardCharsets.UTF_8)); // 26 bytes > 25
        MockHttpServletResponse bigResponse = new MockHttpServletResponse();
        FilterRun bigRun = run(filter, jobsTooBig, bigResponse);
        assertThat(bigRun.chainCalled()).isFalse();
        assertThat(bigResponse.getStatus()).isEqualTo(413);
        assertThat(body(bigResponse).path("code").asText()).isEqualTo("payload_too_large");
    }

    @Test
    void jsonBodyLimitCountsActualBytesWhenContentLengthIsUnknown() throws Exception {
        LimitsProperties limits = new LimitsProperties(4000, 10, 25, 100, 1, 60, 10, 30);
        JsonBodyLimitFilter filter = new JsonBodyLimitFilter(limits, MAPPER);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/query") {
            @Override
            public long getContentLengthLong() {
                return -1;
            }

            @Override
            public int getContentLength() {
                return -1;
            }
        };
        request.setAttribute(ProblemDetails.REQUEST_ID_ATTRIBUTE, "req-chunked");
        request.setContentType("application/json");
        request.setContent("012345678901".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();

        FilterRun result = run(filter, request, response);

        assertThat(result.chainCalled()).isFalse();
        assertThat(response.getStatus()).isEqualTo(413);
    }

    @Test
    void jsonBodyLimitIgnoresNonJsonBodies() throws Exception {
        LimitsProperties limits = new LimitsProperties(4000, 10, 25, 100, 1, 60, 10, 30);
        JsonBodyLimitFilter filter = new JsonBodyLimitFilter(limits, MAPPER);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/query");
        request.setContentType("text/plain");
        request.setContent("012345678901234567890123456789".getBytes(StandardCharsets.UTF_8));

        FilterRun result = run(filter, request, new MockHttpServletResponse());

        assertThat(result.chainCalled()).isTrue();
    }

    // --- LocalExposureGuardFilter ---

    @Test
    void localGuardAllowsDefaultHostsAndMissingOrigin() throws Exception {
        LocalExposureGuardFilter filter = new LocalExposureGuardFilter(localNoKey(), MAPPER);
        for (String host : new String[]{
                "localhost", "localhost:8080", "127.0.0.1", "127.0.0.1:8080",
                "[::1]", "[::1]:8080", "gateway-java:8080", "host.docker.internal:9999",
                "LOCALHOST:8080"
        }) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/health");
            request.addHeader("Host", host);
            FilterRun result = run(filter, request, new MockHttpServletResponse());
            assertThat(result.chainCalled()).as("host=%s", host).isTrue();
        }
    }

    @Test
    void localGuardRejectsDisallowedHostWith403Problem() throws Exception {
        LocalExposureGuardFilter filter = new LocalExposureGuardFilter(localNoKey(), MAPPER);
        for (String host : new String[]{"evil.com", "localhost.evil.com", "localhost:8080@evil.com", "127.0.0.1:abc"}) {
            MockHttpServletRequest request = requestWithRequestId("GET", "/api/health", "req-host");
            request.addHeader("Host", host);
            MockHttpServletResponse response = new MockHttpServletResponse();
            FilterRun result = run(filter, request, response);
            assertThat(result.chainCalled()).as("host=%s", host).isFalse();
            assertThat(response.getStatus()).as("host=%s", host).isEqualTo(403);
            assertThat(response.getContentType()).startsWith("application/problem+json");
            JsonNode json = body(response);
            assertThat(json.path("code").asText()).isEqualTo("forbidden_host");
            assertThat(json.path("request_id").asText()).isEqualTo("req-host");
        }
    }

    @Test
    void localGuardAllowsSameOriginAndRejectsCrossOrigin() throws Exception {
        LocalExposureGuardFilter filter = new LocalExposureGuardFilter(localNoKey(), MAPPER);

        MockHttpServletRequest sameOrigin = new MockHttpServletRequest("GET", "/api/documents");
        sameOrigin.addHeader("Host", "localhost:8080");
        sameOrigin.addHeader("Origin", "http://localhost:8080");
        assertThat(run(filter, sameOrigin, new MockHttpServletResponse()).chainCalled()).isTrue();

        MockHttpServletRequest httpsMismatch = new MockHttpServletRequest("GET", "/api/documents");
        httpsMismatch.addHeader("Host", "localhost:8080");
        httpsMismatch.addHeader("Origin", "https://localhost:8080");
        MockHttpServletResponse response = new MockHttpServletResponse();
        httpsMismatch.setAttribute(ProblemDetails.REQUEST_ID_ATTRIBUTE, "req-origin");
        FilterRun result = run(filter, httpsMismatch, response);
        assertThat(result.chainCalled()).isFalse();
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(body(response).path("code").asText()).isEqualTo("forbidden_origin");

        MockHttpServletRequest cross = new MockHttpServletRequest("GET", "/api/documents");
        cross.addHeader("Host", "localhost:8080");
        cross.addHeader("Origin", "http://evil.example");
        MockHttpServletResponse crossResponse = new MockHttpServletResponse();
        assertThat(run(filter, cross, crossResponse).chainCalled()).isFalse();
        assertThat(crossResponse.getStatus()).isEqualTo(403);
    }

    @Test
    void localGuardHonorsCustomAllowedHostsAndSkippedInPublicMode() throws Exception {
        LocalExposureGuardFilter custom = new LocalExposureGuardFilter(localAllowedHosts("my.local,localhost"), MAPPER);
        MockHttpServletRequest allowed = new MockHttpServletRequest("GET", "/api/health");
        allowed.addHeader("Host", "my.local:8080");
        assertThat(run(custom, allowed, new MockHttpServletResponse()).chainCalled()).isTrue();

        LocalExposureGuardFilter publicGuard = new LocalExposureGuardFilter(publicWithKey(KEY_A), MAPPER);
        MockHttpServletRequest publicRequest = new MockHttpServletRequest("GET", "/api/documents");
        publicRequest.addHeader("Host", "evil.example");
        publicRequest.addHeader("Origin", "http://evil.example");
        assertThat(run(publicGuard, publicRequest, new MockHttpServletResponse()).chainCalled()).isTrue();
    }

    // --- AuthFilter ---

    private static AuthFilter authFilter(SecurityProperties props, RateLimitService rateLimitService) {
        return new AuthFilter(props, new ApiKeyRegistry(new ApiKeysProperties("", ""), props), rateLimitService, MAPPER);
    }

    private static RateLimitService rateLimitService(LimitsProperties limits) {
        return new RateLimitService(limits, MAPPER);
    }

    @Test
    void authFilterAllowsPublicPathsAndLocalNoKeyMode() throws Exception {
        AuthFilter filter = authFilter(localNoKey(), rateLimitService(limits()));
        for (String path : new String[]{
                "/healthz", "/api/health", "/v1/health", "/v1/openapi.yaml", "/", "/app.js", "/styles.css"
        }) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", path);
            assertThat(run(filter, req, new MockHttpServletResponse()).chainCalled()).as("path=%s", path).isTrue();
        }
        MockHttpServletRequest data = new MockHttpServletRequest("GET", "/api/documents");
        assertThat(run(filter, data, new MockHttpServletResponse()).chainCalled()).isTrue();
    }

    @Test
    void authFilterPublicModeRequiresKeyOnProtectedPaths() throws Exception {
        AuthFilter filter = authFilter(publicWithKey(KEY_A), rateLimitService(limits()));
        MockHttpServletRequest request = requestWithRequestId("GET", "/api/documents", "req-auth");
        MockHttpServletResponse response = new MockHttpServletResponse();

        FilterRun result = run(filter, request, response);

        assertThat(result.chainCalled()).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getHeader("WWW-Authenticate")).isEqualTo("Bearer realm=\"ragv2\"");
        assertThat(response.getContentType()).startsWith("application/problem+json");
        JsonNode json = body(response);
        assertThat(json.path("code").asText()).isEqualTo("unauthorized");
        assertThat(json.path("request_id").asText()).isEqualTo("req-auth");
        assertThat(json.path("detail").asText()).doesNotContain(KEY_A);

        MockHttpServletRequest publicHealth = new MockHttpServletRequest("GET", "/api/health");
        assertThat(run(filter, publicHealth, new MockHttpServletResponse()).chainCalled()).isTrue();
        MockHttpServletRequest healthz = new MockHttpServletRequest("GET", "/healthz");
        assertThat(run(filter, healthz, new MockHttpServletResponse()).chainCalled()).isTrue();
        MockHttpServletRequest unknownV1 = new MockHttpServletRequest("GET", "/v1/openapi.yaml");
        assertThat(run(filter, unknownV1, new MockHttpServletResponse()).chainCalled()).isTrue();
    }

    @Test
    void authFilterAcceptsBearerAndApiKeyAliasAndHashesClientIdentity() throws Exception {
        AuthFilter filter = authFilter(publicWithKey(KEY_A), rateLimitService(limits()));

        MockHttpServletRequest bearer = new MockHttpServletRequest("GET", "/api/documents");
        bearer.addHeader("Authorization", "Bearer " + KEY_A);
        FilterRun bearerRun = run(filter, bearer, new MockHttpServletResponse());
        assertThat(bearerRun.chainCalled()).isTrue();
        String expectedHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(KEY_A.getBytes(StandardCharsets.UTF_8)));
        assertThat(bearer.getAttribute(AuthFilter.CLIENT_KEY_ATTRIBUTE)).isEqualTo(expectedHash);

        MockHttpServletRequest alias = new MockHttpServletRequest("GET", "/api/documents");
        alias.addHeader("X-API-Key", KEY_A);
        assertThat(run(filter, alias, new MockHttpServletResponse()).chainCalled()).isTrue();

        MockHttpServletRequest invalid = requestWithRequestId("GET", "/api/documents", "req-invalid");
        invalid.addHeader("Authorization", "Bearer " + KEY_B);
        MockHttpServletResponse invalidResponse = new MockHttpServletResponse();
        assertThat(run(filter, invalid, invalidResponse).chainCalled()).isFalse();
        assertThat(invalidResponse.getStatus()).isEqualTo(401);
        assertThat(invalidResponse.getContentAsString(StandardCharsets.UTF_8)).doesNotContain(KEY_B);
    }

    @Test
    void authFilterBearerWinsOverApiKeyAliasAndQueryStringIsIgnored() throws Exception {
        AuthFilter filter = authFilter(publicWithKey(KEY_A), rateLimitService(limits()));

        MockHttpServletRequest invalidBearer = new MockHttpServletRequest("GET", "/api/documents");
        invalidBearer.addHeader("Authorization", "Bearer " + KEY_B);
        invalidBearer.addHeader("X-API-Key", KEY_A);
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThat(run(filter, invalidBearer, response).chainCalled()).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);

        MockHttpServletRequest validBearer = new MockHttpServletRequest("GET", "/api/documents");
        validBearer.addHeader("Authorization", "Bearer " + KEY_A);
        validBearer.addHeader("X-API-Key", "wrong-key");
        assertThat(run(filter, validBearer, new MockHttpServletResponse()).chainCalled()).isTrue();

        MockHttpServletRequest nonBearer = new MockHttpServletRequest("GET", "/api/documents");
        nonBearer.addHeader("Authorization", "Basic abc");
        nonBearer.addHeader("X-API-Key", KEY_A);
        assertThat(run(filter, nonBearer, new MockHttpServletResponse()).chainCalled()).isFalse();

        MockHttpServletRequest queryOnly = new MockHttpServletRequest("GET", "/api/documents");
        queryOnly.setQueryString("api_key=" + KEY_A);
        queryOnly.addParameter("api_key", KEY_A);
        assertThat(run(filter, queryOnly, new MockHttpServletResponse()).chainCalled()).isFalse();
    }

    @Test
    void authFilterSupportsKeyRotationViaPreviousAndRejectsRetiredKey() throws Exception {
        SecurityProperties rotated = new SecurityProperties("auto", KEY_A, KEY_B, "public", null);
        AuthFilter filter = authFilter(rotated, rateLimitService(limits()));

        MockHttpServletRequest current = new MockHttpServletRequest("GET", "/api/documents");
        current.addHeader("Authorization", "Bearer " + KEY_A);
        assertThat(run(filter, current, new MockHttpServletResponse()).chainCalled()).isTrue();

        MockHttpServletRequest previous = new MockHttpServletRequest("GET", "/api/documents");
        previous.addHeader("Authorization", "Bearer " + KEY_B);
        assertThat(run(filter, previous, new MockHttpServletResponse()).chainCalled()).isTrue();

        MockHttpServletRequest rejected = new MockHttpServletRequest("GET", "/api/documents");
        rejected.addHeader("Authorization", "Bearer " + KEY_C);
        assertThat(run(filter, rejected, new MockHttpServletResponse()).chainCalled()).isFalse();

        SecurityProperties afterRotation = new SecurityProperties("auto", KEY_C, null, "public", null);
        AuthFilter newFilter = authFilter(afterRotation, rateLimitService(limits()));
        MockHttpServletRequest retired = new MockHttpServletRequest("GET", "/api/documents");
        retired.addHeader("Authorization", "Bearer " + KEY_B);
        assertThat(run(newFilter, retired, new MockHttpServletResponse()).chainCalled()).isFalse();

        MockHttpServletRequest newKey = new MockHttpServletRequest("GET", "/api/documents");
        newKey.addHeader("Authorization", "Bearer " + KEY_C);
        assertThat(run(newFilter, newKey, new MockHttpServletResponse()).chainCalled()).isTrue();
    }

    @Test
    void authFilterLocalWithKeyAndOffModeMatrix() throws Exception {
        SecurityProperties localWithKey = new SecurityProperties("auto", KEY_A, null, "local", null);
        AuthFilter requiring = authFilter(localWithKey, rateLimitService(limits()));
        MockHttpServletRequest noKey = new MockHttpServletRequest("GET", "/api/documents");
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThat(run(requiring, noKey, response).chainCalled()).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);

        SecurityProperties off = new SecurityProperties("off", null, null, "public", null);
        AuthFilter disabled = authFilter(off, rateLimitService(limits()));
        MockHttpServletRequest publicNoKey = new MockHttpServletRequest("GET", "/api/documents");
        assertThat(run(disabled, publicNoKey, new MockHttpServletResponse()).chainCalled()).isTrue();
    }

    @Test
    void authFailuresAreRateLimitedAfterConfiguredThreshold() throws Exception {
        LimitsProperties limits = limits(60, 10, 2);
        RateLimitService service = rateLimitService(limits);
        AuthFilter filter = authFilter(publicWithKey(KEY_A), service);

        for (int i = 0; i < 2; i++) {
            MockHttpServletRequest bad = new MockHttpServletRequest("GET", "/api/documents");
            bad.setRemoteAddr("192.0.2.10");
            bad.addHeader("Authorization", "Bearer wrong-key");
            MockHttpServletResponse response = new MockHttpServletResponse();
            assertThat(run(filter, bad, response).chainCalled()).isFalse();
            assertThat(response.getStatus()).isEqualTo(401);
        }

        MockHttpServletRequest third = requestWithRequestId("GET", "/api/documents", "req-429");
        third.setRemoteAddr("192.0.2.10");
        third.addHeader("Authorization", "Bearer wrong-key");
        MockHttpServletResponse limited = new MockHttpServletResponse();
        assertThat(run(filter, third, limited).chainCalled()).isFalse();
        assertThat(limited.getStatus()).isEqualTo(429);
        assertThat(limited.getHeader("Retry-After")).isNotBlank();
        JsonNode json = body(limited);
        assertThat(json.path("code").asText()).isEqualTo("rate_limited");
        assertThat(json.path("request_id").asText()).isEqualTo("req-429");

        MockHttpServletRequest good = new MockHttpServletRequest("GET", "/api/documents");
        good.setRemoteAddr("192.0.2.10");
        good.addHeader("Authorization", "Bearer " + KEY_A);
        assertThat(run(filter, good, new MockHttpServletResponse()).chainCalled()).isTrue();
    }

    // --- RateLimitService (filter + token bucket) ---

    @Test
    void tokenBucketsEnforcePerCategoryAndPerClientLimitsWithRetryAfter() {
        LimitsProperties limits = limits(2, 1, 1);
        RateLimitService service = rateLimitService(limits);

        assertThat(service.tryConsume(RateLimitService.Category.QUERY, "client-a").allowed()).isTrue();
        assertThat(service.tryConsume(RateLimitService.Category.QUERY, "client-a").allowed()).isTrue();
        RateLimitService.Decision denied = service.tryConsume(RateLimitService.Category.QUERY, "client-a");
        assertThat(denied.allowed()).isFalse();
        assertThat(denied.retryAfterSeconds()).isGreaterThanOrEqualTo(1);

        assertThat(service.tryConsume(RateLimitService.Category.QUERY, "client-b").allowed()).isTrue();
        assertThat(service.tryConsume(RateLimitService.Category.INGEST, "client-a").allowed()).isTrue();
        assertThat(service.tryConsume(RateLimitService.Category.INGEST, "client-a").allowed()).isFalse();

        assertThat(service.tryConsume(RateLimitService.Category.AUTH_FAILURE, "client-a").allowed()).isTrue();
        RateLimitService.Decision authDenied = service.tryConsume(RateLimitService.Category.AUTH_FAILURE, "client-a");
        assertThat(authDenied.allowed()).isFalse();
        assertThat(authDenied.retryAfterSeconds()).isGreaterThanOrEqualTo(1);
    }

    @Test
    void tokenBucketsRefillOverTime() {
        LimitsProperties limits = limits(60, 10, 30);
        AtomicLong now = new AtomicLong(1_000_000_000L);
        RateLimitService service = new RateLimitService(limits, MAPPER, now::get);

        assertThat(service.tryConsume(RateLimitService.Category.QUERY, "client").allowed()).isTrue();
        // query limit 60/min = 1 token/sec; advancing 1 second should refill one token
        // consume remaining 59 to exhaust
        for (int i = 0; i < 59; i++) {
            assertThat(service.tryConsume(RateLimitService.Category.QUERY, "client").allowed()).isTrue();
        }
        assertThat(service.tryConsume(RateLimitService.Category.QUERY, "client").allowed()).isFalse();

        now.addAndGet(1_000_000_000L);
        assertThat(service.tryConsume(RateLimitService.Category.QUERY, "client").allowed()).isTrue();
    }

    @Test
    void rateLimitFilterReturns429WithRetryAfterAndUsesKeyIdentity() throws Exception {
        RateLimitService service = rateLimitService(limits(2, 1, 30));
        for (int i = 0; i < 2; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/v1/query");
            req.setAttribute(AuthFilter.IDENTITY_ATTRIBUTE, new ApiKeyIdentity("key-one", "default", Set.of(ApiRole.ADMIN), true));
            assertThat(run(service, req, new MockHttpServletResponse()).chainCalled()).isTrue();
        }
        MockHttpServletRequest third = requestWithRequestId("POST", "/v1/query", "req-rl");
        third.setAttribute(AuthFilter.IDENTITY_ATTRIBUTE, new ApiKeyIdentity("key-one", "default", Set.of(ApiRole.ADMIN), true));
        MockHttpServletResponse limited = new MockHttpServletResponse();
        assertThat(run(service, third, limited).chainCalled()).isFalse();
        assertThat(limited.getStatus()).isEqualTo(429);
        assertThat(limited.getHeader("Retry-After")).isNotBlank();
        assertThat(body(limited).path("code").asText()).isEqualTo("rate_limited");

        MockHttpServletRequest otherClient = new MockHttpServletRequest("POST", "/v1/query");
        otherClient.setAttribute(AuthFilter.IDENTITY_ATTRIBUTE, new ApiKeyIdentity("key-two", "default", Set.of(ApiRole.ADMIN), true));
        assertThat(run(service, otherClient, new MockHttpServletResponse()).chainCalled()).isTrue();

        MockHttpServletRequest ingestFirst = new MockHttpServletRequest("POST", "/v1/ingest");
        ingestFirst.setAttribute(AuthFilter.IDENTITY_ATTRIBUTE, new ApiKeyIdentity("key-one", "default", Set.of(ApiRole.ADMIN), true));
        assertThat(run(service, ingestFirst, new MockHttpServletResponse()).chainCalled()).isTrue();
        MockHttpServletRequest ingestSecond = new MockHttpServletRequest("POST", "/v1/ingest");
        ingestSecond.setAttribute(AuthFilter.IDENTITY_ATTRIBUTE, new ApiKeyIdentity("key-one", "default", Set.of(ApiRole.ADMIN), true));
        assertThat(run(service, ingestSecond, new MockHttpServletResponse()).chainCalled()).isFalse();

        MockHttpServletRequest read = new MockHttpServletRequest("GET", "/v1/documents");
        read.setAttribute(AuthFilter.IDENTITY_ATTRIBUTE, new ApiKeyIdentity("key-one", "default", Set.of(ApiRole.ADMIN), true));
        assertThat(run(service, read, new MockHttpServletResponse()).chainCalled()).isTrue();
    }

    @Test
    void rateLimitFilterFallsBackToRemoteAddr() throws Exception {
        RateLimitService service = rateLimitService(limits(1, 10, 30));
        MockHttpServletRequest first = new MockHttpServletRequest("POST", "/api/query");
        first.setRemoteAddr("198.51.100.7");
        assertThat(run(service, first, new MockHttpServletResponse()).chainCalled()).isTrue();
        MockHttpServletRequest second = new MockHttpServletRequest("POST", "/api/query");
        second.setRemoteAddr("198.51.100.7");
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertThat(run(service, second, response).chainCalled()).isFalse();
        assertThat(response.getStatus()).isEqualTo(429);
    }

    // --- IngestConcurrencyGuard ---

    @Test
    void ingestConcurrencyGuardLimitsConcurrentPermitsAndReleases() {
        IngestConcurrencyGuard one = new IngestConcurrencyGuard(limits());
        assertThat(one.tryAcquire()).isTrue();
        assertThat(one.tryAcquire()).isFalse();
        one.release();
        assertThat(one.tryAcquire()).isTrue();
        one.release();

        LimitsProperties twoLimits = new LimitsProperties(4000, 65536, 22020096, 100, 2, 60, 10, 30);
        IngestConcurrencyGuard two = new IngestConcurrencyGuard(twoLimits);
        assertThat(two.tryAcquire()).isTrue();
        assertThat(two.tryAcquire()).isTrue();
        assertThat(two.tryAcquire()).isFalse();
        two.release();
        two.release();
        assertThat(two.tryAcquire()).isTrue();
    }
}
