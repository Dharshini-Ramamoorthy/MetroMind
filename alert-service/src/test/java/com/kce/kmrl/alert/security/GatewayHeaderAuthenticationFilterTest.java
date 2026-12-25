package com.kce.kmrl.alert.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class GatewayHeaderAuthenticationFilterTest {

    @BeforeEach
    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void shouldFailFastAtStartupIfSecretIsBlank() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> new GatewayHeaderAuthenticationFilter(" "));
        assertTrue(ex.getMessage().contains("alert.security.gateway-secret must be configured"));
    }

    @Test
    void shouldRejectIdentityWhenGatewaySecretDoesNotMatch() throws ServletException, IOException {
        GatewayHeaderAuthenticationFilter filter = new GatewayHeaderAuthenticationFilter("valid-secret");

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/alerts");
        request.addHeader("X-Gateway-Secret", "wrong-secret");
        request.addHeader("X-User-Id", "user1");
        request.addHeader("X-User-Role", "SADA");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        assertEquals(401, response.getStatus());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verifyNoInteractions(chain);
    }

    @Test
    void shouldRejectRequestWhenIdentityHeadersAreMissing() throws ServletException, IOException {
        GatewayHeaderAuthenticationFilter filter = new GatewayHeaderAuthenticationFilter("valid-secret");

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/alerts");
        request.addHeader("X-Gateway-Secret", "valid-secret");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        assertEquals(401, response.getStatus());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verifyNoInteractions(chain);
    }

    @Test
    void shouldAuthenticateWhenGatewaySecretMatches() throws ServletException, IOException {
        GatewayHeaderAuthenticationFilter filter = new GatewayHeaderAuthenticationFilter("valid-secret");

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/v1/alerts");
        request.addHeader("X-Gateway-Secret", "valid-secret");
        request.addHeader("X-User-Id", "user1");
        request.addHeader("X-User-Role", "SADA");
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        assertNotNull(SecurityContextHolder.getContext().getAuthentication());
        assertEquals("user1", SecurityContextHolder.getContext().getAuthentication().getName());
        assertTrue(SecurityContextHolder.getContext().getAuthentication().getAuthorities().stream()
                .anyMatch(a -> a.getAuthority().equals("ROLE_SADA")));
        verify(chain).doFilter(request, response);
    }
}
