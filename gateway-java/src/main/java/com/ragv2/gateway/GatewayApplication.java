package com.ragv2.gateway;

import com.ragv2.gateway.config.ApiKeysProperties;
import com.ragv2.gateway.config.AppProperties;
import com.ragv2.gateway.config.LimitsProperties;
import com.ragv2.gateway.config.SecurityProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties({AppProperties.class, SecurityProperties.class, LimitsProperties.class, ApiKeysProperties.class})
public class GatewayApplication {
    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }
}
