package com.ragv2.gateway.config;

import com.fasterxml.jackson.core.StreamReadConstraints;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class JacksonConfig {
    @Bean
    public Jackson2ObjectMapperBuilderCustomizer ragStreamReadConstraintsCustomizer(LimitsProperties limits) {
        return builder -> builder.postConfigurer(mapper -> {
            int maxStringLength = Math.max(limits.maxIngestJsonBytes(), 20 * 1024 * 1024 + 1024);
            mapper.getFactory().setStreamReadConstraints(
                    StreamReadConstraints.builder()
                            .maxStringLength(maxStringLength)
                            .build()
            );
        });
    }
}
