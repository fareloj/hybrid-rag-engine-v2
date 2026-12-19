package com.ragv2.gateway.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.config.LimitsProperties;
import com.ragv2.gateway.security.ApiKeyIdentity;
import com.ragv2.gateway.service.GatewayMetrics;
import com.ragv2.gateway.security.RequestIdentity;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 40)
public class RateLimitService extends OncePerRequestFilter {
    public enum Category {
        QUERY,
        INGEST,
        AUTH_FAILURE
    }

    public record Decision(boolean allowed, long retryAfterSeconds) {}

    private static final class Bucket {
        double tokens;
        long lastRefillNanos;

        Bucket(double tokens, long lastRefillNanos) {
            this.tokens = tokens;
            this.lastRefillNanos = lastRefillNanos;
        }
    }

    private final LimitsProperties limits;
    private final ObjectMapper objectMapper;
    private final LongSupplier nanoClock;
    private final GatewayMetrics metrics;
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    @Autowired
    public RateLimitService(LimitsProperties limits, ObjectMapper objectMapper, GatewayMetrics metrics) {
        this(limits, objectMapper, System::nanoTime, metrics);
    }

    public RateLimitService(LimitsProperties limits, ObjectMapper objectMapper) {
        this(limits, objectMapper, System::nanoTime, null);
    }

    public RateLimitService(LimitsProperties limits, ObjectMapper objectMapper, LongSupplier nanoClock) {
        this(limits, objectMapper, nanoClock, null);
    }

    public RateLimitService(
            LimitsProperties limits, ObjectMapper objectMapper, LongSupplier nanoClock, GatewayMetrics metrics) {
        this.limits = limits;
        this.objectMapper = objectMapper;
        this.nanoClock = nanoClock;
        this.metrics = metrics;
    }

    public Decision tryConsume(Category category, String clientId) {
        int capacity = capacityFor(category);
        String normalizedClient = clientId == null || clientId.isBlank() ? "unknown" : clientId;
        String key = category.name() + "|" + normalizedClient;
        long now = nanoClock.getAsLong();
        Bucket bucket = buckets.computeIfAbsent(key, ignored -> new Bucket(capacity, now));
        synchronized (bucket) {
            double elapsedSeconds = Math.max(0L, now - bucket.lastRefillNanos) / 1_000_000_000.0;
            double ratePerSecond = capacity / 60.0;
            bucket.tokens = Math.min(capacity, bucket.tokens + elapsedSeconds * ratePerSecond);
            bucket.lastRefillNanos = now;
            if (bucket.tokens >= 1.0) {
                bucket.tokens -= 1.0;
                return new Decision(true, 0L);
            }
            double missing = 1.0 - bucket.tokens;
            long retryAfter = (long) Math.ceil(missing / ratePerSecond);
            if (metrics != null) {
                metrics.recordRateLimitRejection(category);
            }
            return new Decision(false, Math.max(1L, retryAfter));
        }
    }

    private int capacityFor(Category category) {
        return switch (category) {
            case QUERY -> Math.max(1, limits.rateLimitQueryPerMinute());
            case INGEST -> Math.max(1, limits.rateLimitIngestPerMinute());
            case AUTH_FAILURE -> Math.max(1, limits.rateLimitAuthFailuresPerMinute());
        };
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        Category category = categoryFor(request);
        if (category == null) {
            filterChain.doFilter(request, response);
            return;
        }
        Decision decision = tryConsume(category, clientId(request));
        if (!decision.allowed()) {
            ProblemDetails.write(
                    request,
                    response,
                    objectMapper,
                    HttpStatus.TOO_MANY_REQUESTS,
                    "rate_limited",
                    "Rate limit exceeded. Try again later.",
                    null,
                    Map.of("Retry-After", String.valueOf(decision.retryAfterSeconds()))
            );
            return;
        }
        filterChain.doFilter(request, response);
    }

    private static Category categoryFor(HttpServletRequest request) {
        if (!"POST".equalsIgnoreCase(request.getMethod())) {
            return null;
        }
        String path = request.getRequestURI();
        if (path == null) {
            return null;
        }
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }
        if ("/v1/query".equals(path) || "/api/query".equals(path)
                || "/v1/embeddings".equals(path) || "/v1/chat/completions".equals(path)) {
            return Category.QUERY;
        }
        if ("/v1/ingest".equals(path) || "/v1/ingest/jobs".equals(path) || "/api/documents".equals(path)) {
            return Category.INGEST;
        }
        return null;
    }

    private static String clientId(HttpServletRequest request) {
        Object identity = request.getAttribute(AuthFilter.IDENTITY_ATTRIBUTE);
        if (identity instanceof ApiKeyIdentity keyIdentity && keyIdentity.authenticated()) {
            return "key:" + keyIdentity.name();
        }
        if (identity instanceof RequestIdentity requestIdentity && requestIdentity.authenticated()) {
            return "key:" + requestIdentity.name();
        }
        Object key = request.getAttribute(AuthFilter.CLIENT_KEY_ATTRIBUTE);
        if (key instanceof String s && !s.isBlank()) {
            return s;
        }
        String remoteAddr = request.getRemoteAddr();
        return remoteAddr == null || remoteAddr.isBlank() ? "unknown" : remoteAddr;
    }
}
