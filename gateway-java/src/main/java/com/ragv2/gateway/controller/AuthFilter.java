package com.ragv2.gateway.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.config.SecurityProperties;
import com.ragv2.gateway.security.ApiKeyIdentity;
import com.ragv2.gateway.security.ApiKeyRegistry;
import com.ragv2.gateway.security.AuthorizationPolicy;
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
    public static final String IDENTITY_ATTRIBUTE = "rag.identity";
    public static final String TENANT_ATTRIBUTE = "rag.tenant";
    public static final String NAME_ATTRIBUTE = "rag.name";
    private static final Set<String> PUBLIC_PATHS = Set.of(
            "/healthz",
            "/api/health",
            "/v1/health",
            "/v1/openapi.yaml"
    );

    private final SecurityProperties securityProperties;
    private final ApiKeyRegistry registry;
    private final RateLimitService rateLimitService;
    private final ObjectMapper objectMapper;

    public AuthFilter(
            SecurityProperties securityProperties,
            ApiKeyRegistry registry,
            RateLimitService rateLimitService,
            ObjectMapper objectMapper
    ) {
        this.securityProperties = securityProperties;
        this.registry = registry;
        this.rateLimitService = rateLimitService;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String path = path(request);
        // Public paths and all non-API UI/static paths pass through without
        // identity or policy, so health/OpenAPI/UI stay reachable for any key.
        if (!isProtected(path)) {
            filterChain.doFilter(request, response);
            return;
        }

        if (!securityProperties.isAuthRequired(registry.hasAnyKey())) {
            ApiKeyIdentity local = registry.localAnonymous();
            setIdentityAttributes(request, local, null);
            if (!AuthorizationPolicy.allows(local, request.getMethod(), path)) {
                writeForbidden(request, response, requiredPermissionLabel(request.getMethod(), path));
                return;
            }
            filterChain.doFilter(request, response);
            return;
        }

        String presentedKey = extractPresentedKey(request);
        java.util.Optional<ApiKeyIdentity> identity =
                presentedKey == null ? java.util.Optional.empty() : registry.authenticate(presentedKey);

        if (identity.isPresent()) {
            setIdentityAttributes(request, identity.get(),
                    HexFormat.of().formatHex(hash(presentedKey)));
            if (!AuthorizationPolicy.allows(identity.get(), request.getMethod(), path)) {
                writeForbidden(request, response, requiredPermissionLabel(request.getMethod(), path));
                return;
            }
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

    private static void setIdentityAttributes(
            HttpServletRequest request, ApiKeyIdentity identity, String clientKeyHash) {
        request.setAttribute(IDENTITY_ATTRIBUTE, identity);
        request.setAttribute(TENANT_ATTRIBUTE, identity.tenant());
        request.setAttribute(NAME_ATTRIBUTE, identity.name());
        request.setAttribute(AUTHENTICATED_ATTRIBUTE, identity.authenticated());
        if (clientKeyHash != null) {
            request.setAttribute(CLIENT_KEY_ATTRIBUTE, clientKeyHash);
        }
    }

    private static String requiredPermissionLabel(String method, String path) {
        return AuthorizationPolicy.requiredPermission(method, path)
                .map(p -> p.lowerCaseName())
                .orElse("admin");
    }

    private void writeForbidden(HttpServletRequest request, HttpServletResponse response, String label)
            throws IOException {
        ProblemDetails.write(
                request,
                response,
                objectMapper,
                HttpStatus.FORBIDDEN,
                "forbidden",
                "API key lacks required permission '" + label + "'.",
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

    private static byte[] hash(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
