package com.ragv2.gateway;

import com.ragv2.gateway.config.ApiKeysProperties;
import com.ragv2.gateway.config.AppProperties;
import com.ragv2.gateway.config.CorsProperties;
import com.ragv2.gateway.config.JobProperties;
import com.ragv2.gateway.config.LimitsProperties;
import com.ragv2.gateway.config.MetricsProperties;
import com.ragv2.gateway.config.SecurityProperties;
import com.ragv2.gateway.config.TimeoutProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties({AppProperties.class, SecurityProperties.class, LimitsProperties.class, ApiKeysProperties.class, JobProperties.class, CorsProperties.class, MetricsProperties.class, TimeoutProperties.class})
public class GatewayApplication {
    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }
}
