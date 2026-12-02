package com.kce.kmrl.fleet;

import com.kce.kmrl.fleet.config.GlobalExceptionHandler;
import com.kce.kmrl.fleet.controller.FleetController;
import com.kce.kmrl.fleet.exception.DependentServiceUnavailableException;
import com.kce.kmrl.fleet.exception.InvalidRequestException;
import com.kce.kmrl.fleet.exception.TrainNotFoundException;
import com.kce.kmrl.fleet.security.GatewayHeaderAuthenticationFilter;
import com.kce.kmrl.fleet.service.FleetService;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class FleetControllerSecurityAndValidationTest {

    private FleetService fleetService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        fleetService = mock(FleetService.class);
        FleetController controller = new FleetController(fleetService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void gatewayFilterRejectsMissingOrInvalidSecretAndInvalidRole() throws Exception {
        GatewayHeaderAuthenticationFilter filter = new GatewayHeaderAuthenticationFilter();
        ReflectionTestUtils.setField(filter, "gatewaySecret", "expected-secret");
        FilterChain chain = mock(FilterChain.class);

        MockHttpServletRequest wrongSecret = new MockHttpServletRequest("GET", "/api/v1/fleet/summary");
        wrongSecret.addHeader("X-Gateway-Secret", "bad-secret");
        wrongSecret.addHeader("X-User-Id", "oc-1");
        wrongSecret.addHeader("X-User-Role", "OC");
        MockHttpServletResponse res1 = new MockHttpServletResponse();
        filter.doFilter(wrongSecret, res1, chain);
        assertEquals(401, res1.getStatus());

        MockHttpServletRequest badRole = new MockHttpServletRequest("GET", "/api/v1/fleet/summary");
        badRole.addHeader("X-Gateway-Secret", "expected-secret");
        badRole.addHeader("X-User-Id", "user-1");
        badRole.addHeader("X-User-Role", "ADMIN_FORGED");
        MockHttpServletResponse res2 = new MockHttpServletResponse();
        filter.doFilter(badRole, res2, chain);
        assertEquals(401, res2.getStatus());

        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    void statusUpdateRejectsNullOrInvalidStatusWith400() throws Exception {
        mockMvc.perform(put("/api/v1/fleet/TS-01/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":null}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());

        mockMvc.perform(put("/api/v1/fleet/TS-01/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"UNKNOWN_STATUS\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists());
    }

    @Test
    void availabilityReturns400OnInvalidIntervalAnd404WhenTrainMissing() throws Exception {
        when(fleetService.isTrainAvailable("TS-01", "10:00", "09:00"))
                .thenThrow(new InvalidRequestException("Availability end time must be after start time."));
        mockMvc.perform(get("/api/v1/fleet/TS-01/availability")
                        .param("start", "10:00")
                        .param("end", "09:00"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Availability end time must be after start time."));

        when(fleetService.getTrainById(anyString()))
                .thenThrow(new TrainNotFoundException("Train not found: TS-99"));
        mockMvc.perform(get("/api/v1/fleet/TS-99"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("Train not found: TS-99"));
    }

    @Test
    void summaryAndYardReturn503WhenMaintenanceServiceUnavailable() throws Exception {
        when(fleetService.getFleetSummary())
                .thenThrow(new DependentServiceUnavailableException(
                        "Maintenance service is unavailable; train maintenance status cannot be verified."));
        when(fleetService.getYardTrackGroups())
                .thenThrow(new DependentServiceUnavailableException(
                        "Maintenance service is unavailable; train maintenance status cannot be verified."));

        mockMvc.perform(get("/api/v1/fleet/summary"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value(
                        "Maintenance service is unavailable; train maintenance status cannot be verified."));

        mockMvc.perform(get("/api/v1/fleet/yard"))
                .andExpect(status().isServiceUnavailable());
    }
}
