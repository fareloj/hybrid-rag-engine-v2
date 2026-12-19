package com.ragv2.gateway.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

@ConfigurationProperties(prefix = "rag.api-keys")
public record ApiKeysProperties(
        String json,
        String filePath
) {
    @ConstructorBinding
    public ApiKeysProperties {
        json = json == null ? "" : json;
        filePath = filePath == null ? "" : filePath;
    }

    public ApiKeysProperties() {
        this("", "");
    }
}
