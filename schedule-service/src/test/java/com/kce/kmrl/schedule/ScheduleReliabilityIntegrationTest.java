package com.kce.kmrl.schedule;

import com.kce.kmrl.schedule.client.ForecastClient;
import com.kce.kmrl.schedule.client.ResilientFleetClient;
import com.kce.kmrl.schedule.client.ResilientMaintenanceClient;
import com.kce.kmrl.schedule.client.ResilientMaintenanceClient.MaintenanceCheckResult;
import com.kce.kmrl.schedule.dto.ForecastScheduleResponse;
import com.kce.kmrl.schedule.dto.TrainAssetDto;
import com.kce.kmrl.schedule.model.ScheduleTrip;
import com.kce.kmrl.schedule.model.TripStatus;
import com.kce.kmrl.schedule.repository.ScheduleTripRepository;
import com.kce.kmrl.schedule.service.DynamicScheduleEngine;
import com.kce.kmrl.schedule.service.ScheduleGenerationLockService;
import com.kce.kmrl.schedule.service.ScheduleSafetyValidator;
import com.kce.kmrl.schedule.service.ScheduleService;
import com.kce.kmrl.schedule.service.ServiceDayProfileResolver;
import com.kce.kmrl.schedule.service.TrainAssignmentService;
import com.mongodb.client.result.DeleteResult;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestTemplate;

import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

/**
 * Integration-style reliability tests for ScheduleService, ForecastClient fallback,
 * draft-and-activate safety, inter-service header propagation, and concurrency.
 */
class ScheduleReliabilityIntegrationTest {

    private ScheduleTripRepository tripRepository;
    private ResilientFleetClient fleetClient;
    private ResilientMaintenanceClient maintenanceClient;
    private ForecastClient forecastClient;
    private ScheduleSafetyValidator safetyValidator;
    private TrainAssignmentService trainAssignmentService;
    private MockRestServiceServer approverServer;
    private ScheduleService scheduleService;

    private final Map<String, ScheduleTrip> inMemoryDb = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() {
        inMemoryDb.clear();
        tripRepository = mock(ScheduleTripRepository.class);
        when(tripRepository.findByServiceDate(anyString())).thenAnswer(inv -> {
            String date = inv.getArgument(0);
            List<ScheduleTrip> list = new ArrayList<>();
            for (ScheduleTrip t : inMemoryDb.values()) {
                if (date.equals(t.getServiceDate())) {
                    list.add(t);
                }
            }
            return list;
        });
        when(tripRepository.saveAll(anyIterable())).thenAnswer(inv -> {
            Iterable<ScheduleTrip> items = inv.getArgument(0);
            List<ScheduleTrip> saved = new ArrayList<>();
            for (ScheduleTrip t : items) {
                inMemoryDb.put(t.getId(), t);
                saved.add(t);
            }
            return saved;
        });
        doAnswer(inv -> {
            Iterable<ScheduleTrip> items = inv.getArgument(0);
            for (ScheduleTrip t : items) {
                inMemoryDb.remove(t.getId());
            }
            return null;
        }).when(tripRepository).deleteAll(anyIterable());

        fleetClient = mock(ResilientFleetClient.class);
        maintenanceClient = mock(ResilientMaintenanceClient.class);
        forecastClient = mock(ForecastClient.class);

        safetyValidator = new ScheduleSafetyValidator();
        ReflectionTestUtils.setField(safetyValidator, "minDepartureHeadwaySeconds", 420);
        ReflectionTestUtils.setField(safetyValidator, "minArrivalHeadwaySeconds", 420);
        ReflectionTestUtils.setField(safetyValidator, "minSectionSeparationSeconds", 120);
        ReflectionTestUtils.setField(safetyValidator, "minTurnaroundMinutes", 3);
        ReflectionTestUtils.setField(safetyValidator, "minDwellMinutes", 2);

        trainAssignmentService = new TrainAssignmentService(fleetClient, maintenanceClient, safetyValidator);
        ReflectionTestUtils.setField(trainAssignmentService, "minReserveTrains", 2);
        ReflectionTestUtils.setField(trainAssignmentService, "configuredTotalFleetSize", 0);

        RestClient.Builder restClientBuilder = RestClient.builder();
        approverServer = MockRestServiceServer.bindTo(restClientBuilder).build();

        ServiceDayProfileResolver dayProfileResolver = new ServiceDayProfileResolver("", "", 1.0, 1.0, 1.0, 1.0, 1.0);
        DynamicScheduleEngine dynamicScheduleEngine = mock(DynamicScheduleEngine.class);

        scheduleService = new ScheduleService(
                tripRepository,
                dynamicScheduleEngine,
                fleetClient,
                maintenanceClient,
                forecastClient,
                dayProfileResolver,
                restClientBuilder
        );
        ReflectionTestUtils.setField(scheduleService, "safetyValidator", safetyValidator);
        ReflectionTestUtils.setField(scheduleService, "trainAssignmentService", trainAssignmentService);
        MongoTemplate mockMongo = mock(MongoTemplate.class);
        when(mockMongo.remove(any(Query.class), anyString())).thenReturn(DeleteResult.acknowledged(1));
        ScheduleGenerationLockService lockService = new ScheduleGenerationLockService(mockMongo);
        ReflectionTestUtils.setField(lockService, "lockTtlSeconds", 120);
        ReflectionTestUtils.setField(scheduleService, "generationLockService", lockService);
        ReflectionTestUtils.setField(scheduleService, "defaultWeather", "Clear");
        ReflectionTestUtils.setField(scheduleService, "internalServiceSecret", "test-internal-secret");
        ReflectionTestUtils.setField(scheduleService, "fallbackPeakFleet", 20);
        ReflectionTestUtils.setField(scheduleService, "fallbackPeakSlotFleet", 14);
        ReflectionTestUtils.setField(scheduleService, "fallbackOffpeakSlotFleet", 8);
        ReflectionTestUtils.setField(scheduleService, "maxYardReserve", 3);
        ReflectionTestUtils.setField(scheduleService, "minYardReserve", 2);
    }

    private List<TrainAssetDto> buildFleet(int count) {
        List<TrainAssetDto> fleet = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            TrainAssetDto dto = new TrainAssetDto();
            dto.setId(String.format("TS-%02d", i));
            dto.setTrainNumber(String.format("KMRL-%02d", i));
            dto.setStatus("STANDBY");
            dto.setTotalMileageKm(1000 * i);
            fleet.add(dto);
        }
        return fleet;
    }

    private Map<Integer, ForecastScheduleResponse> buildForecastSlots(boolean fallback) {
        Map<Integer, ForecastScheduleResponse> map = new LinkedHashMap<>();
        for (int m = 300; m < 1380; m += 30) {
            ForecastScheduleResponse r = new ForecastScheduleResponse();
            r.setRecommendedHeadwaySeconds(480);
            r.setRecommendedFleetSize(10);
            r.setPeakDemand(520.0);
            r.setPredictedSurgeMultiplier(1.2);
            r.setEstimatedCapacityPct(70);
            r.setFallbackUsed(fallback);
            r.setDataSource(fallback ? "FALLBACK_HEURISTIC" : "SYNTHETIC_XGBOOST_VECTORIZED");
            map.put(m, r);
        }
        return map;
    }

    @Test
    void testScheduleGenerationAndInterServiceCommunication() {
        String futureDate = LocalDate.now().plusDays(2).toString();
        when(fleetClient.getAvailableTrains()).thenReturn(buildFleet(14));
        when(fleetClient.getTotalFleetCount()).thenReturn(14);
        when(maintenanceClient.findTrainsWithActiveTickets(futureDate)).thenReturn(Set.of("TS-14"));
        when(maintenanceClient.fetchActiveMaintenanceTrains(futureDate))
                .thenReturn(MaintenanceCheckResult.available(Set.of("TS-14")));
        when(maintenanceClient.hasOpenTicket(anyString(), any(), eq(futureDate))).thenReturn(false);
        when(forecastClient.getDailyProfile(any(), anyBoolean(), anyBoolean(), anyString()))
                .thenReturn(buildForecastSlots(false));

        approverServer.expect(requestTo("http://approver-service/api/approver/tasks/submit"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Gateway-Secret", "test-internal-secret"))
                .andExpect(header("X-User-Id", "schedule-service"))
                .andRespond(withSuccess("{\"id\":\"task-1\"}", MediaType.APPLICATION_JSON));

        List<ScheduleTrip> generated = scheduleService.generateFullDayScheduleForDate(futureDate, "OC");

        assertFalse(generated.isEmpty(), "Expected operational trips to be generated");
        assertTrue(generated.stream().allMatch(t -> t.getStatus() == TripStatus.PROPOSED));
        assertTrue(generated.stream().noneMatch(t -> "TS-14".equals(t.getAssignedTrainId())),
                "Maintenance-blocked train TS-14 must be excluded");
        assertTrue(generated.stream().allMatch(t -> "AI_FORECAST".equals(t.getSource())));
        approverServer.verify();
    }

    @Test
    void testExistingSchedulePreservedWhenFleetUnavailable() {
        String futureDate = LocalDate.now().plusDays(3).toString();
        ScheduleTrip existing = new ScheduleTrip();
        existing.setId("EXISTING-1");
        existing.setTripCode("RUN-001");
        existing.setServiceDate(futureDate);
        existing.setStatus(TripStatus.PLANNED);
        existing.setStartMinutes(360);
        existing.setEndMinutes(405);
        inMemoryDb.put(existing.getId(), existing);

        when(fleetClient.getAvailableTrains()).thenReturn(Collections.emptyList());
        when(fleetClient.getStandbyTrains()).thenReturn(Collections.emptyList());
        when(maintenanceClient.fetchActiveMaintenanceTrains(futureDate))
                .thenReturn(MaintenanceCheckResult.available(Collections.emptySet()));

        assertThrows(IllegalStateException.class,
                () -> scheduleService.generateFullDayScheduleForDate(futureDate, "OC"));

        assertTrue(inMemoryDb.containsKey("EXISTING-1"),
                "Existing valid schedule must not be deleted when fleet-service returns empty");
        verify(tripRepository, never()).deleteAll(anyIterable());
    }

    @Test
    void testForecastClientApiFailureActivatesVisibleFallback() {
        ForecastClient realClient = new ForecastClient("http://forecast-service:8002", "test-secret");
        RestTemplate rt = (RestTemplate) ReflectionTestUtils.getField(realClient, "restTemplate");
        MockRestServiceServer forecastServer = MockRestServiceServer.bindTo(rt).build();

        forecastServer.expect(requestTo(org.hamcrest.Matchers.containsString("/api/v1/forecast/daily-profile")))
                .andExpect(header("X-Gateway-Secret", "test-secret"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        LocalDate target = LocalDate.now().plusDays(2);
        Map<Integer, ForecastScheduleResponse> slots = realClient.getDailyProfile(target, false, false, "Clear");

        assertFalse(slots.isEmpty(), "Fallback should still provide 30-min slots");
        assertTrue(slots.values().stream().allMatch(ForecastScheduleResponse::isFallbackUsed),
                "Fallback flag must be visible to callers");
        assertTrue(slots.values().stream().allMatch(s -> "FALLBACK_HEURISTIC".equals(s.getDataSource())));
        forecastServer.verify();
    }

    @Test
    void testScheduleGenerationMarksFallbackOnTripsAndApprovalTask() {
        String futureDate = LocalDate.now().plusDays(4).toString();
        when(fleetClient.getAvailableTrains()).thenReturn(buildFleet(12));
        when(fleetClient.getTotalFleetCount()).thenReturn(12);
        when(maintenanceClient.findTrainsWithActiveTickets(futureDate)).thenReturn(Collections.emptySet());
        when(maintenanceClient.fetchActiveMaintenanceTrains(futureDate))
                .thenReturn(MaintenanceCheckResult.available(Collections.emptySet()));
        when(maintenanceClient.hasOpenTicket(anyString(), any(), eq(futureDate))).thenReturn(false);
        when(forecastClient.getDailyProfile(any(), anyBoolean(), anyBoolean(), anyString()))
                .thenReturn(buildForecastSlots(true));

        approverServer.expect(requestTo("http://approver-service/api/approver/tasks/submit"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("[FALLBACK HEURISTIC]")))
                .andRespond(withSuccess("{\"id\":\"task-fb\"}", MediaType.APPLICATION_JSON));

        List<ScheduleTrip> generated = scheduleService.generateFullDayScheduleForDate(futureDate, "SADA");

        assertFalse(generated.isEmpty());
        assertTrue(generated.stream().allMatch(t -> "FALLBACK_HEURISTIC".equals(t.getSource())));
        approverServer.verify();
    }

    @Test
    void testConcurrentScheduleGenerationRequestsAreSerializedWithoutDuplicates() throws Exception {
        String futureDate = LocalDate.now().plusDays(5).toString();
        when(fleetClient.getAvailableTrains()).thenReturn(buildFleet(14));
        when(fleetClient.getTotalFleetCount()).thenReturn(14);
        when(maintenanceClient.findTrainsWithActiveTickets(futureDate)).thenReturn(Collections.emptySet());
        when(maintenanceClient.fetchActiveMaintenanceTrains(futureDate))
                .thenReturn(MaintenanceCheckResult.available(Collections.emptySet()));
        when(maintenanceClient.hasOpenTicket(anyString(), any(), eq(futureDate))).thenReturn(false);
        when(forecastClient.getDailyProfile(any(), anyBoolean(), anyBoolean(), anyString()))
                .thenReturn(buildForecastSlots(false));

        approverServer.expect(org.springframework.test.web.client.ExpectedCount.twice(),
                        requestTo("http://approver-service/api/approver/tasks/submit"))
                .andRespond(withSuccess("{\"id\":\"task-conc\"}", MediaType.APPLICATION_JSON));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch startGate = new CountDownLatch(1);
        AtomicInteger successCount = new AtomicInteger(0);

        Callable<List<ScheduleTrip>> task = () -> {
            startGate.await(5, TimeUnit.SECONDS);
            List<ScheduleTrip> res = scheduleService.generateFullDayScheduleForDate(futureDate, "OC");
            successCount.incrementAndGet();
            return res;
        };

        Future<List<ScheduleTrip>> f1 = pool.submit(task);
        Future<List<ScheduleTrip>> f2 = pool.submit(task);
        startGate.countDown();

        List<ScheduleTrip> r1 = f1.get(30, TimeUnit.SECONDS);
        List<ScheduleTrip> r2 = f2.get(30, TimeUnit.SECONDS);
        pool.shutdownNow();

        assertEquals(2, successCount.get());
        List<ScheduleTrip> persisted = scheduleService.getTripsByDate(futureDate);
        assertEquals(r2.size(), persisted.size(),
                "Serialized runs must replace prior run cleanly without leaving duplicate schedules");
        assertEquals(r1.size(), r2.size());
        assertTrue(persisted.stream().noneMatch(t -> t.getStatus() == TripStatus.DRAFT));
    }
}
