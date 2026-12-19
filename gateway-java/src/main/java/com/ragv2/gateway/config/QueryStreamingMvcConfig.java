package com.ragv2.gateway.config;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.method.support.HandlerMethodReturnValueHandler;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

import java.util.ArrayList;
import java.util.List;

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
                        List<HandlerMethodReturnValueHandler> updated = new ArrayList<>();
                        updated.add(new QueryStreamingReturnValueHandler());
                        updated.addAll(existing);
                        adapter.setReturnValueHandlers(updated);
                    }
                }
                return bean;
            }
        };
    }
}
