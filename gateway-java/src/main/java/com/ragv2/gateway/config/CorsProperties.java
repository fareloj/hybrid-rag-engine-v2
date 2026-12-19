package com.ragv2.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

@ConfigurationProperties(prefix = "rag.cors")
public record CorsProperties(String allowedOrigins, long maxAgeSeconds) {
    private static final long MAX_AGE_LIMIT_SECONDS = 86400L;
    private static final Pattern HOST_PATTERN = Pattern.compile("^[A-Za-z0-9._-]+$");

    public CorsProperties {
        if (maxAgeSeconds < 0 || maxAgeSeconds > MAX_AGE_LIMIT_SECONDS) {
            throw new IllegalArgumentException(
                    "rag.cors.max-age-seconds must be between 0 and " + MAX_AGE_LIMIT_SECONDS + "."
            );
        }
        // Validate eagerly so invalid configuration fails application startup.
        parseOrigins(allowedOrigins);
    }

    public Set<String> allowedOriginSet() {
        return parseOrigins(allowedOrigins);
    }

    public boolean allowsOrigin(String origin) {
        if (origin == null || origin.isBlank()) {
            return false;
        }
        Set<String> allowed = allowedOriginSet();
        if (allowed.contains(origin.trim().toLowerCase(Locale.ROOT))) {
            return true;
        }
        try {
            return allowed.contains(parseOrigin(origin));
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static Set<String> parseOrigins(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        LinkedHashSet<String> origins = new LinkedHashSet<>();
        String[] entries = raw.split(",", -1);
        for (String rawEntry : entries) {
            origins.add(parseOrigin(rawEntry));
        }
        return Collections.unmodifiableSet(origins);
    }

    private static String parseOrigin(String rawEntry) {
        if (rawEntry == null) {
            throw new IllegalArgumentException("rag.cors.allowed-origins contains an empty entry.");
        }
        for (int i = 0; i < rawEntry.length(); i++) {
            if (Character.isISOControl(rawEntry.charAt(i))) {
                throw new IllegalArgumentException("rag.cors.allowed-origins contains control characters.");
            }
        }
        String entry = rawEntry.trim();
        if (entry.isEmpty()) {
            throw new IllegalArgumentException("rag.cors.allowed-origins contains an empty entry.");
        }
        for (int i = 0; i < entry.length(); i++) {
            char c = entry.charAt(i);
            if (Character.isWhitespace(c) || Character.isSpaceChar(c)) {
                throw new IllegalArgumentException("rag.cors.allowed-origins contains whitespace.");
            }
        }
        if (entry.contains("*")) {
            throw new IllegalArgumentException("rag.cors.allowed-origins does not support wildcards.");
        }
        URI uri;
        try {
            uri = new URI(entry);
        } catch (URISyntaxException ex) {
            throw new IllegalArgumentException("rag.cors.allowed-origins contains an invalid origin.", ex);
        }
        String scheme = uri.getScheme();
        if (scheme == null) {
            throw new IllegalArgumentException("rag.cors.allowed-origins requires an http or https scheme.");
        }
        String normalizedScheme = scheme.toLowerCase(Locale.ROOT);
        if (!"http".equals(normalizedScheme) && !"https".equals(normalizedScheme)) {
            throw new IllegalArgumentException("rag.cors.allowed-origins requires an http or https scheme.");
        }
        if (uri.isOpaque()
                || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null
                || uri.getRawFragment() != null
                || (uri.getRawPath() != null && !uri.getRawPath().isEmpty())
                || uri.getRawAuthority() == null
                || uri.getRawAuthority().isEmpty()) {
            throw new IllegalArgumentException(
                    "rag.cors.allowed-origins entries must be scheme://host[:port] without path, query, fragment or userinfo."
            );
        }
        if (uri.getRawAuthority().startsWith("[") && uri.getHost() == null) {
            throw new IllegalArgumentException("rag.cors.allowed-origins contains an invalid IPv6 literal.");
        }
        String authority = normalizeAuthority(uri.getRawAuthority());
        return normalizedScheme + "://" + authority;
    }

    private static String normalizeAuthority(String rawAuthority) {
        if (rawAuthority.indexOf('@') >= 0) {
            throw new IllegalArgumentException("rag.cors.allowed-origins does not allow userinfo.");
        }
        String host;
        int port = -1;
        if (rawAuthority.charAt(0) == '[') {
            int close = rawAuthority.indexOf(']');
            if (close < 0) {
                throw new IllegalArgumentException("rag.cors.allowed-origins contains an invalid IPv6 literal.");
            }
            String literal = rawAuthority.substring(1, close);
            if (literal.isEmpty() || literal.indexOf(':') < 0 || !isValidIpv6Literal(literal)) {
                throw new IllegalArgumentException("rag.cors.allowed-origins contains an invalid IPv6 literal.");
            }
            String rest = rawAuthority.substring(close + 1);
            if (!rest.isEmpty()) {
                if (!rest.startsWith(":")) {
                    throw new IllegalArgumentException("rag.cors.allowed-origins contains an invalid authority.");
                }
                port = validatePort(rest.substring(1));
            }
            host = rawAuthority.substring(0, close + 1).toLowerCase(Locale.ROOT);
        } else {
            int firstColon = rawAuthority.indexOf(':');
            int lastColon = rawAuthority.lastIndexOf(':');
            if (firstColon != lastColon) {
                throw new IllegalArgumentException(
                        "rag.cors.allowed-origins requires brackets around IPv6 literals."
                );
            }
            if (firstColon >= 0) {
                host = rawAuthority.substring(0, firstColon);
                port = validatePort(rawAuthority.substring(firstColon + 1));
            } else {
                host = rawAuthority;
            }
            if (host.isEmpty() || !HOST_PATTERN.matcher(host).matches()) {
                throw new IllegalArgumentException("rag.cors.allowed-origins contains an invalid host.");
            }
            host = host.toLowerCase(Locale.ROOT);
        }
        return port < 0 ? host : host + ":" + port;
    }

    private static boolean isValidIpv6Literal(String literal) {
        if (literal.indexOf(":::", 0) >= 0) {
            return false;
        }
        boolean hasColon = false;
        for (int i = 0; i < literal.length(); i++) {
            char c = literal.charAt(i);
            boolean hex = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F');
            if (hex) {
                continue;
            }
            if (c == ':') {
                hasColon = true;
                continue;
            }
            if (c == '.') {
                continue;
            }
            return false;
        }
        return hasColon;
    }

    private static int validatePort(String port) {
        if (port == null || port.isEmpty()) {
            throw new IllegalArgumentException("rag.cors.allowed-origins contains an invalid port.");
        }
        for (int i = 0; i < port.length(); i++) {
            char c = port.charAt(i);
            if (c < '0' || c > '9') {
                throw new IllegalArgumentException("rag.cors.allowed-origins contains an invalid port.");
            }
        }
        int start = 0;
        while (start < port.length() - 1 && port.charAt(start) == '0') {
            start++;
        }
        String significant = port.substring(start);
        if (significant.length() > 5) {
            throw new IllegalArgumentException("rag.cors.allowed-origins port must be between 1 and 65535.");
        }
        int value = Integer.parseInt(significant);
        if (value < 1 || value > 65535) {
            throw new IllegalArgumentException("rag.cors.allowed-origins port must be between 1 and 65535.");
        }
        return value;
    }
}
