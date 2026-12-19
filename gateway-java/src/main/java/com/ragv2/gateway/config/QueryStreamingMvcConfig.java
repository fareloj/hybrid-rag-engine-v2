package com.ragv2.gateway.config;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.ReflectionUtils;
import org.springframework.web.method.support.HandlerMethodReturnValueHandler;
import org.springframework.web.servlet.mvc.method.annotation.HttpEntityMethodProcessor;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityReturnValueHandler;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

@Configuration
public class QueryStreamingMvcConfig {
    @Bean
    static BeanPostProcessor queryStreamingReturnValueHandlerPostProcessor() {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof RequestMappingHandlerAdapter adapter) {
                    List<HandlerMethodReturnValueHandler> existing = adapter.getReturnValueHandlers();
                    if (existing != null
                            && existing.stream().noneMatch(QueryStreamingReturnValueHandler.class::isInstance)) {
                        HttpEntityMethodProcessor entityProcessor = existing.stream()
                                .map(QueryStreamingMvcConfig::extractHttpEntityProcessor)
                                .filter(Objects::nonNull)
                                .findFirst()
                                .orElseThrow(() -> new IllegalStateException(
                                        "HttpEntityMethodProcessor is required for sync response delegation."));
                        List<HandlerMethodReturnValueHandler> updated = new ArrayList<>();
                        updated.add(new QueryStreamingReturnValueHandler(entityProcessor));
                        updated.addAll(existing);
                        adapter.setReturnValueHandlers(updated);
                    }
                }
                return bean;
            }
        };
    }

    private static HttpEntityMethodProcessor extractHttpEntityProcessor(
            HandlerMethodReturnValueHandler handler
    ) {
        if (handler instanceof HttpEntityMethodProcessor processor) {
            return processor;
        }
        if (handler instanceof ResponseEntityReturnValueHandler) {
            Field field = ReflectionUtils.findField(
                    ResponseEntityReturnValueHandler.class, "httpEntityMethodProcessor");
            if (field != null) {
                ReflectionUtils.makeAccessible(field);
                Object value = ReflectionUtils.getField(field, handler);
                if (value instanceof HttpEntityMethodProcessor processor) {
                    return processor;
                }
            }
        }
        return null;
    }
}
