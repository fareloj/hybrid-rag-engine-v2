package com.ragv2.gateway;

import com.ragv2.gateway.config.TimeoutProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TimeoutPropertiesTest {

    @Test
    void registeredInGatewayApplicationConfigurationProperties() {
        EnableConfigurationProperties registration =
                GatewayApplication.class.getAnnotation(EnableConfigurationProperties.class);
        assertThat(registration).isNotNull();
        assertThat(registration.value()).contains(TimeoutProperties.class);
    }

    @Test
    void defaultsAndValidValuesAreExposed() {
        TimeoutProperties defaults = new TimeoutProperties();
        assertThat(defaults.aiPythonMs()).isEqualTo(120000);
        assertThat(defaults.engineRustMs()).isEqualTo(60000);
        assertThat(defaults.healthProbeMs()).isEqualTo(2000);
        assertThat(defaults.streamTimeoutMs()).isEqualTo(180000);

        TimeoutProperties explicit = new TimeoutProperties(1000, 2000, 3000, 4000);
        assertThat(explicit.aiPythonMs()).isEqualTo(1000);
        assertThat(explicit.engineRustMs()).isEqualTo(2000);
        assertThat(explicit.healthProbeMs()).isEqualTo(3000);
        assertThat(explicit.streamTimeoutMs()).isEqualTo(4000);
    }

    @Test
    void nonPositiveValuesAreRejected() {
        assertThatThrownBy(() -> new TimeoutProperties(0, 60000, 2000, 180000))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ai-python");
        assertThatThrownBy(() -> new TimeoutProperties(120000, 0, 2000, 180000))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("engine-rust");
        assertThatThrownBy(() -> new TimeoutProperties(120000, 60000, -1, 180000))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("health-probe");
        assertThatThrownBy(() -> new TimeoutProperties(120000, 60000, 2000, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("stream-timeout");
    }
}
