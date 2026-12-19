package com.ragv2.gateway.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ragv2.gateway.controller.RagCorsFilter;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Configuration
public class CorsConfig {
    @Bean
    public CorsConfigurationSource ragCorsConfigurationSource(CorsProperties corsProperties) {
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        Set<String> origins = corsProperties.allowedOriginSet();
        if (!origins.isEmpty()) {
            CorsConfiguration configuration = new CorsConfiguration();
            configuration.setAllowedOrigins(new ArrayList<>(origins));
            configuration.setAllowedMethods(List.of("GET", "POST", "DELETE", "OPTIONS"));
            configuration.setAllowedHeaders(List.of(
                    "Authorization",
                    "X-API-Key",
                    "Content-Type",
                    "Idempotency-Key",
                    "X-Request-Id"
            ));
            configuration.setExposedHeaders(List.of(
                    "X-Request-Id",
                    "Retry-After",
                    "Idempotent-Replayed",
                    "Location",
                    "X-Total-Count",
                    "Link"
            ));
            configuration.setAllowCredentials(false);
            configuration.setMaxAge(corsProperties.maxAgeSeconds());
            source.registerCorsConfiguration("/**", configuration);
        }
        return source;
    }

    @Bean
    public RagCorsFilter ragCorsFilter(
            CorsConfigurationSource ragCorsConfigurationSource,
            ObjectMapper objectMapper
    ) {
        return new RagCorsFilter(ragCorsConfigurationSource, objectMapper);
    }

    @Bean
    public FilterRegistrationBean<RagCorsFilter> ragCorsFilterRegistration(
            RagCorsFilter ragCorsFilter,
            CorsProperties corsProperties
    ) {
        FilterRegistrationBean<RagCorsFilter> registration = new FilterRegistrationBean<>(ragCorsFilter);
        registration.setName("ragCorsFilter");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 5);
        registration.addUrlPatterns("/*");
        boolean enabled = !corsProperties.allowedOriginSet().isEmpty();
        registration.setEnabled(enabled);
        return registration;
    }
}
