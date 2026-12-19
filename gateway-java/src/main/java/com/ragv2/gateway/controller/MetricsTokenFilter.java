package com.ragv2.gateway.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.config.MetricsProperties;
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
import java.util.Map;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 26)
public class MetricsTokenFilter extends OncePerRequestFilter {
    private final MetricsProperties metricsProperties;
    private final ObjectMapper objectMapper;

    public MetricsTokenFilter(MetricsProperties metricsProperties, ObjectMapper objectMapper) {
        this.metricsProperties = metricsProperties;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        if (!metricsProperties.enabled()
                || metricsProperties.token() == null
                || metricsProperties.token().isBlank()
                || !"/metrics".equals(path(request))) {
            filterChain.doFilter(request, response);
            return;
        }

        String presented = presentedToken(request);
        byte[] expected = metricsProperties.token().getBytes(StandardCharsets.UTF_8);
        byte[] actual = presented == null ? new byte[0] : presented.getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expected, actual)) {
            ProblemDetails.write(
                    request,
                    response,
                    objectMapper,
                    HttpStatus.UNAUTHORIZED,
                    "unauthorized",
                    "Authentication required.",
                    null,
                    Map.of("WWW-Authenticate", "Bearer realm=\"ragv2-metrics\"")
            );
            return;
        }
        filterChain.doFilter(request, response);
    }

    private static String presentedToken(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        if (authorization == null
                || authorization.length() <= 7
                || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return null;
        }
        String token = authorization.substring(7).trim();
        return token.isEmpty() ? null : token;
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
}
