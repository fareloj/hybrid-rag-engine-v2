package com.ragv2.gateway.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.config.SecurityProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 30)
public class AuthFilter extends OncePerRequestFilter {
    public static final String CLIENT_KEY_ATTRIBUTE = "rag.clientKey";
    public static final String AUTHENTICATED_ATTRIBUTE = "rag.authenticated";
    private static final Set<String> PUBLIC_PATHS = Set.of(
            "/healthz",
            "/api/health",
            "/v1/health",
            "/v1/openapi.yaml"
    );

    private final SecurityProperties securityProperties;
    private final RateLimitService rateLimitService;
    private final ObjectMapper objectMapper;
    private final byte[] currentKeyHash;
    private final byte[] previousKeyHash;

    public AuthFilter(
            SecurityProperties securityProperties,
            RateLimitService rateLimitService,
            ObjectMapper objectMapper
    ) {
        this.securityProperties = securityProperties;
        this.rateLimitService = rateLimitService;
        this.objectMapper = objectMapper;
        this.currentKeyHash = hashOrNull(securityProperties.apiKey());
        this.previousKeyHash = hashOrNull(securityProperties.apiKeyPrevious());
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String path = path(request);
        if (!securityProperties.isAuthRequired() || !isProtected(path)) {
            filterChain.doFilter(request, response);
            return;
        }

        String presentedKey = extractPresentedKey(request);
        byte[] candidateHash = hash(presentedKey != null ? presentedKey : "");
        boolean valid = false;
        if (currentKeyHash != null) {
            valid |= MessageDigest.isEqual(candidateHash, currentKeyHash);
        }
        if (previousKeyHash != null) {
            valid |= MessageDigest.isEqual(candidateHash, previousKeyHash);
        }

        if (presentedKey != null && valid) {
            request.setAttribute(CLIENT_KEY_ATTRIBUTE, HexFormat.of().formatHex(candidateHash));
            request.setAttribute(AUTHENTICATED_ATTRIBUTE, Boolean.TRUE);
            filterChain.doFilter(request, response);
            return;
        }

        String clientId = remoteAddress(request);
        RateLimitService.Decision decision =
                rateLimitService.tryConsume(RateLimitService.Category.AUTH_FAILURE, clientId);
        if (!decision.allowed()) {
            ProblemDetails.write(
                    request,
                    response,
                    objectMapper,
                    HttpStatus.TOO_MANY_REQUESTS,
                    "rate_limited",
                    "Too many failed authentication attempts.",
                    null,
                    Map.of("Retry-After", String.valueOf(decision.retryAfterSeconds()))
            );
            return;
        }

        response.setHeader("WWW-Authenticate", "Bearer realm=\"ragv2\"");
        ProblemDetails.write(
                request,
                response,
                objectMapper,
                HttpStatus.UNAUTHORIZED,
                "unauthorized",
                "Authentication required.",
                null,
                null
        );
    }

    private static String path(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path == null) {
            return "";
        }
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            return path.substring(contextPath.length());
        }
        return path;
    }

    private static boolean isProtected(String path) {
        boolean apiOrV1 = "/api".equals(path) || path.startsWith("/api/")
                || "/v1".equals(path) || path.startsWith("/v1/");
        if (!apiOrV1) {
            return false;
        }
        return !PUBLIC_PATHS.contains(path);
    }

    private static String extractPresentedKey(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        if (authorization != null) {
            if (authorization.length() > 7 && authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
                String token = authorization.substring(7).trim();
                return token.isEmpty() ? null : token;
            }
            return null;
        }
        String apiKey = request.getHeader("X-API-Key");
        if (apiKey != null) {
            String token = apiKey.trim();
            return token.isEmpty() ? null : token;
        }
        return null;
    }

    private static String remoteAddress(HttpServletRequest request) {
        String remoteAddr = request.getRemoteAddr();
        return remoteAddr == null || remoteAddr.isBlank() ? "unknown" : remoteAddr;
    }

    private static byte[] hashOrNull(String key) {
        return key == null ? null : hash(key);
    }

    private static byte[] hash(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
