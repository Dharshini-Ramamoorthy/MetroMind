package com.kce.kmrl.gateway.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.PathContainer;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import reactor.core.publisher.Mono;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.List;

@Component
public class JwtAuthenticationFilter implements GlobalFilter, Ordered {
    private static final Logger log = LoggerFactory.getLogger(JwtAuthenticationFilter.class);
    private static final List<PathPattern> PUBLIC_PATHS = List.of(
            PathPatternParser.defaultInstance.parse("/api/v1/auth/**"),
            PathPatternParser.defaultInstance.parse("/actuator/health"),
            PathPatternParser.defaultInstance.parse("/actuator/info")
    );

    private final SecretKey signingKey;
    private final String gatewayInternalSecret;

    public JwtAuthenticationFilter(@Value("${jwt.secret}") String jwtSecret,
                                   @Value("${gateway.internal-secret}") String gatewayInternalSecret) {
        if (gatewayInternalSecret == null || gatewayInternalSecret.isBlank()) {
            throw new IllegalStateException("GATEWAY_INTERNAL_SECRET must be configured.");
        }
        try {
            this.signingKey = io.jsonwebtoken.security.Keys.hmacShaKeyFor(
                    io.jsonwebtoken.io.Decoders.BASE64.decode(jwtSecret));
        } catch (RuntimeException ex) {
            throw new IllegalStateException("JWT_SECRET must be valid Base64 and contain a sufficiently strong signing key.", ex);
        }
        this.gatewayInternalSecret = gatewayInternalSecret;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String path = exchange.getRequest().getURI().getPath();
        if (exchange.getRequest().getMethod() != null
                && "OPTIONS".equalsIgnoreCase(exchange.getRequest().getMethod().name())) {
            return chain.filter(exchange);
        }
        if (isPublic(path)) return chain.filter(exchange);

        String authHeader = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (authHeader == null || !authHeader.startsWith("Bearer ")) {
            return reject(exchange, "Missing or malformed Authorization header.");
        }

        String userId;
        String role;
        try {
            Claims claims = Jwts.parser().verifyWith(signingKey).build()
                    .parseSignedClaims(authHeader.substring(7)).getPayload();
            userId = claims.getSubject();
            role = claims.get("role", String.class);
            if (userId == null || userId.isBlank() || role == null || role.isBlank()) {
                return reject(exchange, "Token is missing required identity claims.");
            }
        } catch (Exception ex) {
            log.debug("Token rejected for {}: {}", path, ex.getClass().getSimpleName());
            return reject(exchange, "Invalid or expired token.");
        }

        final String finalUserId = userId;
        final String finalRole = role;
        ServerHttpRequest request = exchange.getRequest().mutate().headers(headers -> {
            headers.remove("X-User-Id");
            headers.remove("X-User-Role");
            headers.remove("X-Gateway-Secret");
            headers.set("X-User-Id", finalUserId);
            headers.set("X-User-Role", finalRole);
            headers.set("X-Gateway-Secret", gatewayInternalSecret);
        }).build();
        return chain.filter(exchange.mutate().request(request).build());
    }

    private boolean isPublic(String path) {
        PathContainer requestPath = PathContainer.parsePath(path);
        return PUBLIC_PATHS.stream().anyMatch(pattern -> pattern.matches(requestPath));
    }

    private Mono<Void> reject(ServerWebExchange exchange, String message) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        response.getHeaders().setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        String body = "{\"status\":401,\"error\":\"Unauthorized\",\"message\":\"" + message + "\"}";
        DataBuffer buffer = response.bufferFactory().wrap(body.getBytes(StandardCharsets.UTF_8));
        return response.writeWith(Mono.just(buffer));
    }

    @Override
    public int getOrder() { return -1; }
}
