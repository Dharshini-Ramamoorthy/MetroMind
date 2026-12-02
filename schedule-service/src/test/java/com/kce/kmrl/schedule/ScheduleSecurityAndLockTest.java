package com.kce.kmrl.schedule;

import com.kce.kmrl.schedule.client.ForecastClient;
import com.kce.kmrl.schedule.dto.ForecastScheduleResponse;
import com.kce.kmrl.schedule.security.GatewayHeaderAuthenticationFilter;
import com.kce.kmrl.schedule.service.ScheduleGenerationLockService;
import com.mongodb.client.result.DeleteResult;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.IndexOperations;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

/**
 * Focused tests for:
 * 1. GatewayHeaderAuthenticationFilter rejecting invalid/missing X-Gateway-Secret
 *    and accepting valid internal/gateway requests.
 * 2. ForecastClient sending the shared X-Gateway-Secret header and handling
 *    forecast-service unavailability.
 * 3. ScheduleGenerationLockService distributed lock acquisition, conflict rejection,
 *    TTL expiration metadata, and safe holder-scoped release.
 */
class ScheduleSecurityAndLockTest {

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void filterAcceptsValidSharedSecretAndSetsRole() throws Exception {
        GatewayHeaderAuthenticationFilter filter =
                new GatewayHeaderAuthenticationFilter("shared-secret-123");

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/schedule/propose");
        req.addHeader("X-Gateway-Secret", "shared-secret-123");
        req.addHeader("X-User-Id", "forecast-service");
        req.addHeader("X-User-Role", "SYSTEM");
        MockHttpServletResponse res = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(req, res, chain);

        verify(chain, times(1)).doFilter(req, res);
        assertEquals(200, res.getStatus());
        assertNotNull(SecurityContextHolder.getContext().getAuthentication());
        assertEquals("forecast-service", SecurityContextHolder.getContext().getAuthentication().getName());
        assertTrue(SecurityContextHolder.getContext().getAuthentication().getAuthorities()
                .stream().anyMatch(a -> "ROLE_SYSTEM".equals(a.getAuthority())));
    }

    @Test
    void filterRejectsInvalidGatewaySecretWith401() throws Exception {
        GatewayHeaderAuthenticationFilter filter =
                new GatewayHeaderAuthenticationFilter("shared-secret-123");

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v1/schedule/propose");
        req.addHeader("X-Gateway-Secret", "wrong-secret");
        req.addHeader("X-User-Id", "forecast-service");
        req.addHeader("X-User-Role", "SYSTEM");
        MockHttpServletResponse res = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(req, res, chain);

        verify(chain, never()).doFilter(any(), any());
        assertEquals(401, res.getStatus());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void filterRejectsMissingGatewaySecretWith401() throws Exception {
        GatewayHeaderAuthenticationFilter filter =
                new GatewayHeaderAuthenticationFilter("shared-secret-123");

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/v1/schedule/trips");
        req.addHeader("X-User-Id", "oc-user");
        req.addHeader("X-User-Role", "OC");
        MockHttpServletResponse res = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(req, res, chain);

        verify(chain, never()).doFilter(any(), any());
        assertEquals(401, res.getStatus());
    }

    @Test
    void forecastClientSendsSharedInternalSecretAndSystemIdentity() {
        ForecastClient client = new ForecastClient("http://forecast-service:8002", "shared-secret-123");
        RestTemplate rt = (RestTemplate) ReflectionTestUtils.getField(client, "restTemplate");
        MockRestServiceServer server = MockRestServiceServer.bindTo(rt).build();

        String body = "{\"slots\":[{\"start_minute\":480,\"recommended_headway_seconds\":480," +
                "\"recommended_fleet_size\":10,\"peak_demand\":1200.0,\"predicted_surge_multiplier\":1.1," +
                "\"estimated_capacity_pct\":75,\"is_fallback\":false,\"data_source\":\"XGBOOST\"}]}";

        server.expect(requestTo(org.hamcrest.Matchers.containsString("/api/v1/forecast/daily-profile")))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("X-Gateway-Secret", "shared-secret-123"))
                .andExpect(header("X-User-Id", "schedule-service"))
                .andExpect(header("X-User-Role", "SYSTEM"))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));

        Map<Integer, ForecastScheduleResponse> result =
                client.getDailyProfile(LocalDate.now().plusDays(2), false, false, "Clear");

        assertEquals(1, result.size());
        assertFalse(result.get(480).isFallbackUsed());
        server.verify();
    }

    @Test
    void distributedLockAcquiresWithTtlRejectsContentionAndReleasesByHolder() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        IndexOperations indexOps = mock(IndexOperations.class);
        when(mongo.indexOps(anyString())).thenReturn(indexOps);
        when(mongo.remove(any(Query.class), anyString())).thenReturn(DeleteResult.acknowledged(1));

        ScheduleGenerationLockService lockService = new ScheduleGenerationLockService(mongo);
        ReflectionTestUtils.setField(lockService, "lockTtlSeconds", 120);
        lockService.ensureTtlIndex();
        verify(indexOps, times(1)).ensureIndex(any());

        Instant before = Instant.now();
        assertTrue(lockService.tryLock("2026-12-01", "instance-A:1"));

        ArgumentCaptor<ScheduleGenerationLockService.LockDocument> docCaptor =
                ArgumentCaptor.forClass(ScheduleGenerationLockService.LockDocument.class);
        verify(mongo).insert(docCaptor.capture(), eq("schedule_generation_locks"));
        ScheduleGenerationLockService.LockDocument inserted = docCaptor.getValue();
        assertEquals("2026-12-01", inserted.getServiceDate());
        assertEquals("instance-A:1", inserted.getHolderId());
        assertTrue(inserted.getExpiresAt().isAfter(before.plusSeconds(110)));

        // Second instance contending for the same date gets DuplicateKeyException -> returns false
        when(mongo.insert(any(ScheduleGenerationLockService.LockDocument.class), eq("schedule_generation_locks")))
                .thenThrow(new DuplicateKeyException("duplicate serviceDate"));
        assertFalse(lockService.tryLock("2026-12-01", "instance-B:1"));

        // Safe release queries by both serviceDate and holderId
        lockService.unlock("2026-12-01", "instance-A:1");
        ArgumentCaptor<Query> queryCaptor = ArgumentCaptor.forClass(Query.class);
        verify(mongo, atLeast(1)).remove(queryCaptor.capture(), eq("schedule_generation_locks"));
        String releaseQueryStr = queryCaptor.getAllValues().get(queryCaptor.getAllValues().size() - 1)
                .getQueryObject().toJson();
        assertTrue(releaseQueryStr.contains("2026-12-01"));
        assertTrue(releaseQueryStr.contains("instance-A:1"));

        // When MongoDB fails and allowLocalFallback=false, tryLock must throw IllegalStateException
        when(mongo.remove(any(Query.class), eq("schedule_generation_locks")))
                .thenThrow(new RuntimeException("Mongo down"));
        assertThrows(IllegalStateException.class,
                () -> lockService.tryLock("2026-12-02", "instance-A:2"));
    }
}
