package com.ragv2.gateway.controller;

import com.ragv2.gateway.model.UpstreamServiceException;
import com.ragv2.gateway.service.ApiProblemException;
import com.ragv2.gateway.service.PayloadTooLargeException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

@RestControllerAdvice
public class ApiExceptionHandler {
    private static final Logger LOG = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(ApiProblemException.class)
    public ResponseEntity<Map<String, Object>> handleApiProblem(
            ApiProblemException ex,
            HttpServletRequest request
    ) {
        return problem(
                request,
                ex.getStatus(),
                ex.getCode(),
                ex.getDetail(),
                null,
                ex.getHeaders()
        );
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleIllegalArgument(
            IllegalArgumentException ex,
            HttpServletRequest request
    ) {
        String detail = ex.getMessage() != null && !ex.getMessage().isBlank()
                ? ex.getMessage()
                : "Bad request.";
        return problem(request, HttpStatus.BAD_REQUEST, "validation_error", detail, null, null);
    }

    @ExceptionHandler(PayloadTooLargeException.class)
    public ResponseEntity<Map<String, Object>> handlePayloadTooLarge(
            PayloadTooLargeException ex,
            HttpServletRequest request
    ) {
        String detail = ex.getMessage() != null && !ex.getMessage().isBlank()
                ? ex.getMessage()
                : "Payload exceeds the maximum allowed size.";
        return problem(request, HttpStatus.PAYLOAD_TOO_LARGE, "payload_too_large", detail, null, null);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, Object>> handleMaxUploadSize(
            MaxUploadSizeExceededException ex,
            HttpServletRequest request
    ) {
        return problem(
                request,
                HttpStatus.PAYLOAD_TOO_LARGE,
                "payload_too_large",
                "Uploaded file exceeds the maximum allowed size.",
                null,
                null
        );
    }

    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<Map<String, Object>> handleMultipart(
            MultipartException ex,
            HttpServletRequest request
    ) {
        return problem(
                request,
                HttpStatus.BAD_REQUEST,
                "validation_error",
                "Malformed multipart request.",
                null,
                null
        );
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleUnreadableBody(
            HttpMessageNotReadableException ex,
            HttpServletRequest request
    ) {
        return problem(
                request,
                HttpStatus.BAD_REQUEST,
                "validation_error",
                "Malformed request body.",
                null,
                null
        );
    }

    @ExceptionHandler({
            MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class,
            MissingServletRequestPartException.class,
            ServletRequestBindingException.class
    })
    public ResponseEntity<Map<String, Object>> handleRequestBinding(Exception ex, HttpServletRequest request) {
        return problem(
                request,
                HttpStatus.BAD_REQUEST,
                "validation_error",
                "Invalid request.",
                null,
                null
        );
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, BindException.class, HandlerMethodValidationException.class})
    public ResponseEntity<Map<String, Object>> handleValidation(Exception ex, HttpServletRequest request) {
        return problem(
                request,
                HttpStatus.BAD_REQUEST,
                "validation_error",
                "Request validation failed.",
                null,
                null
        );
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleUnsupportedMediaType(
            HttpMediaTypeNotSupportedException ex,
            HttpServletRequest request
    ) {
        return problem(
                request,
                HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                "unsupported_media_type",
                "Unsupported media type.",
                null,
                null
        );
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<Map<String, Object>> handleNotAcceptable(
            HttpMediaTypeNotAcceptableException ex,
            HttpServletRequest request
    ) {
        return problem(
                request,
                HttpStatus.NOT_ACCEPTABLE,
                "not_acceptable",
                "Not acceptable.",
                null,
                null
        );
    }

    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<Map<String, Object>> handleNotFound(Exception ex, HttpServletRequest request) {
        return problem(
                request,
                HttpStatus.NOT_FOUND,
                "not_found",
                "Resource not found.",
                null,
                null
        );
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMethodNotAllowed(
            HttpRequestMethodNotSupportedException ex,
            HttpServletRequest request
    ) {
        Map<String, String> headers = null;
        if (ex.getSupportedHttpMethods() != null && !ex.getSupportedHttpMethods().isEmpty()) {
            String allow = ex.getSupportedHttpMethods().stream()
                    .map(method -> method.name())
                    .sorted()
                    .collect(Collectors.joining(", "));
            headers = Map.of("Allow", allow);
        }
        return problem(
                request,
                HttpStatus.METHOD_NOT_ALLOWED,
                "method_not_allowed",
                "Method not allowed.",
                null,
                headers
        );
    }

    @ExceptionHandler(UpstreamServiceException.class)
    public ResponseEntity<Map<String, Object>> handleUpstream(
            UpstreamServiceException ex,
            HttpServletRequest request
    ) {
        if (isLegacyApi(request)) {
            int rawStatus = ex.getStatusCode();
            int code = rawStatus >= 400 && rawStatus < 600 ? rawStatus : 502;
            HttpStatus status = HttpStatus.resolve(code);
            if (status == null) {
                status = HttpStatus.BAD_GATEWAY;
            }
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("service", ex.getService() != null ? ex.getService() : "upstream");
            String problemCode = status == HttpStatus.CONFLICT
                    ? "conflict"
                    : (status == HttpStatus.SERVICE_UNAVAILABLE ? "service_unavailable" : "upstream_unavailable");
            String detail = ex.getDetail() != null && !ex.getDetail().isBlank()
                    ? ex.getDetail()
                    : "Upstream service error.";
            return problem(request, status, problemCode, detail, extra, null);
        }

        int upstreamStatus = ex.getStatusCode();
        if (isV1IngestPath(request)) {
            if (upstreamStatus == 415) {
                return problem(
                        request,
                        HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                        "unsupported_media_type",
                        "Unsupported file type.",
                        null,
                        null
                );
            }
            if (upstreamStatus == 422) {
                return problem(
                        request,
                        HttpStatus.UNPROCESSABLE_ENTITY,
                        "unprocessable_entity",
                        "The document could not be parsed.",
                        null,
                        null
                );
            }
            if (upstreamStatus == 501) {
                return problem(
                        request,
                        HttpStatus.UNPROCESSABLE_ENTITY,
                        "unprocessable_entity",
                        "Image ingestion is not supported in demo mode; configure a vision-capable provider.",
                        null,
                        null
                );
            }
        }
        if (upstreamStatus == 409) {
            return problem(
                    request,
                    HttpStatus.CONFLICT,
                    "conflict",
                    "Embedding dimension mismatch.",
                    null,
                    null
            );
        }
        if (upstreamStatus == 429 || upstreamStatus == 503) {
            return problem(
                    request,
                    HttpStatus.SERVICE_UNAVAILABLE,
                    "service_unavailable",
                    "Upstream service is temporarily unavailable.",
                    null,
                    Map.of("Retry-After", "1")
            );
        }
        return problem(
                request,
                HttpStatus.BAD_GATEWAY,
                "upstream_unavailable",
                "Upstream service returned an error.",
                null,
                null
        );
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleUnexpected(
            Exception ex,
            HttpServletRequest request
    ) {
        String path = "";
        if (request != null) {
            path = RequestPaths.path(request);
            int queryIndex = path.indexOf('?');
            if (queryIndex >= 0) {
                path = path.substring(0, queryIndex);
            }
        }
        LOG.error(
                "Unhandled request error request_id={} path={} type={}",
                ProblemDetails.requestId(request),
                path,
                ex.getClass().getName()
        );
        return problem(
                request,
                HttpStatus.INTERNAL_SERVER_ERROR,
                "internal_error",
                "An unexpected error occurred.",
                null,
                null
        );
    }

    private static boolean isLegacyApi(HttpServletRequest request) {
        String path = RequestPaths.path(request);
        return "/api".equals(path) || path.startsWith("/api/");
    }

    private static boolean isV1IngestPath(HttpServletRequest request) {
        return "/v1/ingest".equals(RequestPaths.path(request));
    }

    private static ResponseEntity<Map<String, Object>> problem(
            HttpServletRequest request,
            HttpStatus status,
            String code,
            String detail,
            Map<String, Object> extra,
            Map<String, String> headers
    ) {
        return ProblemDetails.responseEntity(request, status, code, detail, extra, headers);
    }
}
