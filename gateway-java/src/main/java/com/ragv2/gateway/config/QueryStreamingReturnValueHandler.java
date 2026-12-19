package com.ragv2.gateway.config;

import com.ragv2.gateway.controller.OpenAiController;
import com.ragv2.gateway.controller.V1Controller;
import org.springframework.core.MethodParameter;
import org.springframework.http.ResponseEntity;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodReturnValueHandler;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.servlet.mvc.method.annotation.HttpEntityMethodProcessor;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBodyReturnValueHandler;

import java.lang.reflect.Method;
import java.util.Objects;

/**
 * Spring 6.2 only detects {@link StreamingResponseBody} return values through a
 * declared generic type of {@code ResponseEntity<StreamingResponseBody>}.
 * V1 query and OpenAI chat return {@code ResponseEntity<?>} because the same
 * handler serves both the synchronous JSON response and the SSE streaming
 * response, so this handler routes SSE responses to Spring's streaming handler
 * and delegates synchronous ResponseEntity responses to the existing
 * {@link HttpEntityMethodProcessor} (preserving content negotiation and the
 * Boot-configured message converters).
 */
public class QueryStreamingReturnValueHandler implements HandlerMethodReturnValueHandler {
    private final HttpEntityMethodProcessor entityDelegate;
    private final StreamingResponseBodyReturnValueHandler streamingDelegate =
            new StreamingResponseBodyReturnValueHandler();

    public QueryStreamingReturnValueHandler(HttpEntityMethodProcessor entityDelegate) {
        this.entityDelegate = Objects.requireNonNull(entityDelegate, "entityDelegate");
    }

    @Override
    public boolean supportsReturnType(MethodParameter returnType) {
        if (returnType == null || !ResponseEntity.class.isAssignableFrom(returnType.getParameterType())) {
            return false;
        }
        Method method = returnType.getMethod();
        if (method == null) {
            return false;
        }
        Class<?> containing = returnType.getContainingClass();
        if (containing == null) {
            return false;
        }
        String methodName = method.getName();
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
        entityDelegate.handleReturnValue(returnValue, returnType, mavContainer, webRequest);
    }
}
