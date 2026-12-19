package com.ragv2.gateway.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.config.CorsProperties;
import com.ragv2.gateway.config.SecurityProperties;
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
import java.util.Locale;
import java.util.Set;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class LocalExposureGuardFilter extends OncePerRequestFilter {
    private final SecurityProperties securityProperties;
    private final ObjectMapper objectMapper;
    private final CorsProperties corsProperties;

    public LocalExposureGuardFilter(SecurityProperties securityProperties, ObjectMapper objectMapper) {
        this(securityProperties, objectMapper, new CorsProperties("", 600));
    }

    @Autowired
    public LocalExposureGuardFilter(
            SecurityProperties securityProperties,
            ObjectMapper objectMapper,
            CorsProperties corsProperties
    ) {
        this.securityProperties = securityProperties;
        this.objectMapper = objectMapper;
        this.corsProperties = corsProperties;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        if (!securityProperties.isLocalExposure()) {
            filterChain.doFilter(request, response);
            return;
        }

        String hostHeader = effectiveHostHeader(request);
        String hostname = extractHostname(hostHeader);
        Set<String> allowedHosts = securityProperties.allowedHostSet();
        if (hostname == null || !allowedHosts.contains(hostname)) {
            ProblemDetails.write(
                    request,
                    response,
                    objectMapper,
                    HttpStatus.FORBIDDEN,
                    "forbidden_host",
                    "Host is not allowed.",
                    null,
                    null
            );
            return;
        }

        String origin = request.getHeader("Origin");
        if (origin != null) {
            String scheme = request.getScheme() != null ? request.getScheme() : "http";
            String expectedOrigin = scheme + "://" + hostHeader;
            if (!origin.equalsIgnoreCase(expectedOrigin) && !corsProperties.allowsOrigin(origin)) {
                ProblemDetails.write(
                        request,
                        response,
                        objectMapper,
                        HttpStatus.FORBIDDEN,
                        "forbidden_origin",
                        "Origin is not allowed.",
                        null,
                        null
                );
                return;
            }
        }

        filterChain.doFilter(request, response);
    }

    private static String effectiveHostHeader(HttpServletRequest request) {
        String host = request.getHeader("Host");
        if (host != null && !host.isBlank()) {
            return host.trim();
        }
        String serverName = request.getServerName();
        if (serverName == null || serverName.isBlank()) {
            return null;
        }
        int port = request.getServerPort();
        if (port > 0 && port != 80 && port != 443) {
            return serverName + ":" + port;
        }
        return serverName;
    }

    static String extractHostname(String hostHeader) {
        if (hostHeader == null) {
            return null;
        }
        String host = hostHeader.trim();
        if (host.isEmpty() || host.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))) {
            return null;
        }
        if (host.startsWith("[")) {
            int end = host.indexOf(']');
            if (end < 0) {
                return null;
            }
            String rest = host.substring(end + 1);
            if (!rest.isEmpty()) {
                if (!rest.startsWith(":") || !isValidPort(rest.substring(1))) {
                    return null;
                }
            }
            return host.substring(0, end + 1).toLowerCase(Locale.ROOT);
        }
        int colon = host.indexOf(':');
        String hostname;
        if (colon >= 0) {
            if (host.indexOf(':', colon + 1) >= 0) {
                return null;
            }
            hostname = host.substring(0, colon);
            if (!isValidPort(host.substring(colon + 1))) {
                return null;
            }
        } else {
            hostname = host;
        }
        if (hostname.isEmpty() || !hostname.matches("[A-Za-z0-9._-]+")) {
            return null;
        }
        return hostname.toLowerCase(Locale.ROOT);
    }

    private static boolean isValidPort(String port) {
        if (port.isEmpty() || port.length() > 5) {
            return false;
        }
        for (int i = 0; i < port.length(); i++) {
            if (!Character.isDigit(port.charAt(i))) {
                return false;
            }
        }
        return true;
    }
}
