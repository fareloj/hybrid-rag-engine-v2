package com.ragv2.gateway.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.DefaultCorsProcessor;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

@Order(Ordered.HIGHEST_PRECEDENCE + 5)
public class RagCorsFilter extends OncePerRequestFilter {
    private final CorsConfigurationSource configurationSource;
    private final ObjectMapper objectMapper;

    public RagCorsFilter(CorsConfigurationSource configurationSource, ObjectMapper objectMapper) {
        this.configurationSource = configurationSource;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        CorsConfiguration configuration = configurationSource.getCorsConfiguration(request);
        if (configuration == null) {
            // CORS disabled (empty allowlist): preserve legacy pass-through behavior.
            filterChain.doFilter(request, response);
            return;
        }
        ProblemDetailsCorsProcessor processor = new ProblemDetailsCorsProcessor(request, objectMapper);
        boolean valid = processor.processRequest(configuration, request, response);
        if (valid && !org.springframework.web.cors.CorsUtils.isPreFlightRequest(request)) {
            filterChain.doFilter(request, response);
        }
    }

    private static final class ProblemDetailsCorsProcessor extends DefaultCorsProcessor {
        private final HttpServletRequest servletRequest;
        private final ObjectMapper objectMapper;

        private ProblemDetailsCorsProcessor(HttpServletRequest servletRequest, ObjectMapper objectMapper) {
            this.servletRequest = servletRequest;
            this.objectMapper = objectMapper;
        }

        @Override
        protected void rejectRequest(ServerHttpResponse response) throws IOException {
            if (response instanceof ServletServerHttpResponse servletResponse) {
                ProblemDetails.write(
                        servletRequest,
                        servletResponse.getServletResponse(),
                        objectMapper,
                        HttpStatus.FORBIDDEN,
                        "forbidden_origin",
                        "Origin is not allowed.",
                        null,
                        null
                );
                return;
            }
            super.rejectRequest(response);
        }
    }
}
