package com.ragv2.gateway.controller;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.util.UrlPathHelper;

/**
 * Canonical in-application request path used for security/contents
 * classification. Delegates to Spring MVC's own {@link UrlPathHelper}
 * defaults (context-path aware, percent-decoded, semicolon/matrix content
 * removed) so filter decisions see the same path Spring MVC routing sees.
 * Raw {@code getRequestURI()} values must never be matched directly:
 * variants such as {@code /%6detrics}, {@code /metrics;foo=1} or
 * {@code /v1;/documents} reach the same handlers without the raw spelling.
 */
public final class RequestPaths {
    private RequestPaths() {
    }

    public static String path(HttpServletRequest request) {
        if (request == null) {
            return "";
        }
        try {
            String path = UrlPathHelper.defaultInstance.getPathWithinApplication(request);
            if (path == null) {
                return "";
            }
            // getPathWithinApplication removes semicolon content before
            // percent-decoding, so an encoded %3b reintroduces a ';' that
            // contains matrix parameters. Strip once more on the decoded
            // path so encoded variants classify like their plain forms
            // (in a real container Tomcat decodes %3b into servletPath,
            // where Spring routing applies the same removal).
            return UrlPathHelper.defaultInstance.removeSemicolonContent(path);
        } catch (RuntimeException ex) {
            // Undecodable input: fall back to the raw in-application path.
            // Such requests fail MVC mapping itself, and the fallback keeps
            // the previous context-stripping behavior instead of throwing.
            String uri = request.getRequestURI();
            if (uri == null) {
                return "";
            }
            String contextPath = request.getContextPath();
            if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
                return uri.substring(contextPath.length());
            }
            return uri;
        }
    }
}
