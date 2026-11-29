package com.kce.kmrl.fleet.config;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.web.client.RestTemplate;

@Configuration
public class RestClientConfig {

    @Value("${internal.service-secret:${fleet.security.gateway-secret:${GATEWAY_INTERNAL_SECRET:}}}")
    private String internalSecret;

    @Bean
    public RestTemplate restTemplate(RestTemplateBuilder builder) {
        RestTemplateBuilder configuredBuilder = builder
            .setConnectTimeout(Duration.ofSeconds(3))
            .setReadTimeout(Duration.ofSeconds(5));

        if (internalSecret != null && !internalSecret.isBlank()) {
            configuredBuilder = configuredBuilder.additionalInterceptors((request, body, execution) -> {
                if (!request.getHeaders().containsKey("X-Gateway-Secret")) {
                    request.getHeaders().set("X-Gateway-Secret", internalSecret);
                }
                return execution.execute(request, body);
            });
        }
        return configuredBuilder.build();
    }
}
