package com.kce.kmrl.approver.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Set;

@Component
public class GatewayHeaderAuthenticationFilter extends OncePerRequestFilter {

    private static final Set<String> ALLOWED_ROLES = Set.of("OC", "MDS", "SADA", "ADMIN", "SYSTEM");
    private final String gatewaySecret;

    public GatewayHeaderAuthenticationFilter(@Value("${approver.security.gateway-secret}") String gatewaySecret) {
        if (gatewaySecret == null || gatewaySecret.isBlank()) {
            throw new IllegalStateException("approver.security.gateway-secret must be configured and non-blank.");
        }
        this.gatewaySecret = gatewaySecret;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String path = request.getRequestURI();
        if ("/actuator/health".equals(path) || "/actuator/info".equals(path)) {
            filterChain.doFilter(request, response);
            return;
        }

        String presented = request.getHeader("X-Gateway-Secret");
        if (presented == null || !MessageDigest.isEqual(
                gatewaySecret.getBytes(StandardCharsets.UTF_8),
                presented.getBytes(StandardCharsets.UTF_8))) {
            reject(response, "Missing or incorrect gateway secret");
            return;
        }

        String userId = request.getHeader("X-User-Id");
        String role = request.getHeader("X-User-Role");
        if (userId == null || userId.isBlank() || role == null || role.isBlank()) {
            reject(response, "Missing gateway caller identity");
            return;
        }

        String cleanRole = role.trim().toUpperCase(Locale.ROOT);
        if (cleanRole.startsWith("ROLE_")) cleanRole = cleanRole.substring(5);
        if (!ALLOWED_ROLES.contains(cleanRole)) {
            reject(response, "Unrecognized caller role");
            return;
        }

        var authentication = new UsernamePasswordAuthenticationToken(
                userId.trim(), null, Set.of(new SimpleGrantedAuthority("ROLE_" + cleanRole)));
        SecurityContextHolder.getContext().setAuthentication(authentication);
        filterChain.doFilter(request, response);
    }

    private void reject(HttpServletResponse response, String message) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json");
        response.getWriter().write("{\"status\":401,\"error\":\"Unauthorized\",\"message\":\"" + message + "\"}");
    }
}
