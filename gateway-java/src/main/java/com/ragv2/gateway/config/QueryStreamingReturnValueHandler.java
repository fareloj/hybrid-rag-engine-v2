package com.ragv2.gateway.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.controller.OpenAiController;
import com.ragv2.gateway.controller.V1Controller;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.method.support.HandlerMethodReturnValueHandler;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBodyReturnValueHandler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Spring 6.2 only detects {@link StreamingResponseBody} return values through a
 * declared generic type of {@code ResponseEntity<StreamingResponseBody>}.
 * V1 query returns {@code ResponseEntity<?>} because the same handler serves
 * both the synchronous JSON response and the SSE streaming response, so this
 * handler handles SSE responses returned as {@code ResponseEntity<?>} while
 * preserving the synchronous JSON serialization path.
 */
public class QueryStreamingReturnValueHandler implements HandlerMethodReturnValueHandler {
    private static final ObjectMapper SYNC_MAPPER = new ObjectMapper();
    private final StreamingResponseBodyReturnValueHandler streamingDelegate =
            new StreamingResponseBodyReturnValueHandler();

    @Override
    public boolean supportsReturnType(MethodParameter returnType) {
        if (!ResponseEntity.class.isAssignableFrom(returnType.getParameterType())) {
            return false;
        }
        Class<?> containing = returnType.getContainingClass();
        String methodName = returnType.getMethod().getName();
        if (containing == null) {
            return false;
        }
        if (V1Controller.class.isAssignableFrom(containing) && "query".equals(methodName)) {
            return true;
        }
        return OpenAiController.class.isAssignableFrom(containing)
                && "chatCompletions".equals(methodName);
    }

    @Override
    public void handleReturnValue(
            Object returnValue,
            MethodParameter returnType,
            ModelAndViewContainer mavContainer,
            NativeWebRequest webRequest
    ) throws Exception {
        if (returnValue instanceof ResponseEntity<?> entity
                && entity.getBody() instanceof StreamingResponseBody) {
            streamingDelegate.handleReturnValue(returnValue, returnType, mavContainer, webRequest);
            return;
        }
        writeSyncEntity((ResponseEntity<?>) returnValue, mavContainer, webRequest);
    }

    private static void writeSyncEntity(
            ResponseEntity<?> entity,
            ModelAndViewContainer mavContainer,
            NativeWebRequest webRequest
    ) throws IOException {
        HttpServletResponse response = webRequest.getNativeResponse(HttpServletResponse.class);
        if (response == null && webRequest instanceof ServletWebRequest servletWebRequest) {
            response = servletWebRequest.getResponse();
        }
        if (response == null) {
            throw new IllegalStateException("No HttpServletResponse available.");
        }
        HttpServletResponse targetResponse = response;
        targetResponse.setStatus(entity.getStatusCode().value());
        entity.getHeaders().forEach((name, values) -> {
            if (HttpHeaders.CONTENT_TYPE.equalsIgnoreCase(name)) {
                return;
            }
            for (String value : values) {
                targetResponse.addHeader(name, value);
            }
        });
        MediaType contentType = entity.getHeaders().getContentType();
        targetResponse.setCharacterEncoding(StandardCharsets.UTF_8.name());
        targetResponse.setContentType(contentType != null
                ? contentType.toString()
                : MediaType.APPLICATION_JSON_VALUE);
        if (entity.getBody() != null) {
            SYNC_MAPPER.writeValue(targetResponse.getOutputStream(), entity.getBody());
        }
        mavContainer.setRequestHandled(true);
    }
}
