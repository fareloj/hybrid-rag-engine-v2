package com.ragv2.gateway.controller;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

@Component("ragRequestContextFilter")
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestContextFilter extends OncePerRequestFilter {
    public static final String MDC_KEY = "request_id";
    public static final String REQUEST_START_ATTRIBUTE = "rag.requestStartNanos";
    private static final Logger LOG = LoggerFactory.getLogger(RequestContextFilter.class);
    private static final Pattern REQUEST_ID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");

    public record CompletionContext(String requestId, String method, String path, long startNanos) {
        public long elapsedMs() {
            return TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - startNanos));
        }

        public void logCompleted(int status) {
            String previous = MDC.get(MDC_KEY);
            MDC.put(MDC_KEY, requestId);
            try {
                LOG.info(
                        "request completed method={} path={} status={} duration_ms={}",
                        method,
                        path,
                        status,
                        elapsedMs()
                );
            } finally {
                if (previous == null) {
                    MDC.remove(MDC_KEY);
                } else {
                    MDC.put(MDC_KEY, previous);
                }
            }
        }
    }

    public static CompletionContext captureCompletion(HttpServletRequest request) {
        String requestId = null;
        Object requestIdAttribute = request.getAttribute(ProblemDetails.REQUEST_ID_ATTRIBUTE);
        if (requestIdAttribute instanceof String value && !value.isBlank()) {
            requestId = value;
        }
        if (requestId == null) {
            String incoming = request.getHeader(ProblemDetails.REQUEST_ID_HEADER);
            if (incoming != null && REQUEST_ID_PATTERN.matcher(incoming).matches()) {
                requestId = incoming;
            }
        }
        if (requestId == null) {
            requestId = ProblemDetails.requestId(request);
        }
        Object startAttribute = request.getAttribute(REQUEST_START_ATTRIBUTE);
        long startNanos = startAttribute instanceof Long value ? value : System.nanoTime();
        String method = request.getMethod() != null ? request.getMethod() : "";
        String path = completionPath(request);
        return new CompletionContext(requestId, method, path, startNanos);
    }

    private static String completionPath(HttpServletRequest request) {
        String path = RequestPaths.path(request);
        int queryIndex = path.indexOf('?');
        if (queryIndex >= 0) {
            path = path.substring(0, queryIndex);
        }
        return path;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String incoming = request.getHeader(ProblemDetails.REQUEST_ID_HEADER);
        String requestId = incoming != null && REQUEST_ID_PATTERN.matcher(incoming).matches()
                ? incoming
                : UUID.randomUUID().toString();

        request.setAttribute(ProblemDetails.REQUEST_ID_ATTRIBUTE, requestId);
        long start = System.nanoTime();
        request.setAttribute(REQUEST_START_ATTRIBUTE, start);
        response.setHeader(ProblemDetails.REQUEST_ID_HEADER, requestId);
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "no-referrer");
        CompletionContext completion = captureCompletion(request);

        MDC.put(MDC_KEY, requestId);
        try {
            filterChain.doFilter(request, response);
        } finally {
            if (!request.isAsyncStarted()) {
                completion.logCompleted(response.getStatus());
            }
            MDC.remove(MDC_KEY);
        }
    }
}
