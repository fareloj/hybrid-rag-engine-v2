package com.ragv2.gateway.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

@ConfigurationProperties(prefix = "rag.timeouts")
public record TimeoutProperties(
        int aiPythonMs,
        int engineRustMs,
        int healthProbeMs,
        int streamTimeoutMs
) {
    private static final Logger LOG = LoggerFactory.getLogger(TimeoutProperties.class);

    @ConstructorBinding
    public TimeoutProperties {
        if (aiPythonMs <= 0) {
            throw new IllegalArgumentException("rag.timeouts.ai-python-ms must be positive.");
        }
        if (engineRustMs <= 0) {
            throw new IllegalArgumentException("rag.timeouts.engine-rust-ms must be positive.");
        }
        if (healthProbeMs <= 0) {
            throw new IllegalArgumentException("rag.timeouts.health-probe-ms must be positive.");
        }
        if (streamTimeoutMs <= 0) {
            throw new IllegalArgumentException("rag.timeouts.stream-timeout-ms must be positive.");
        }
        if (streamTimeoutMs < aiPythonMs) {
            LOG.warn(
                    "rag.timeouts.stream-timeout-ms ({}) is lower than rag.timeouts.ai-python-ms ({}); "
                            + "streaming responses may time out before upstream completion.",
                    streamTimeoutMs,
                    aiPythonMs
            );
        }
    }

    public TimeoutProperties() {
        this(120000, 60000, 2000, 180000);
    }
}
