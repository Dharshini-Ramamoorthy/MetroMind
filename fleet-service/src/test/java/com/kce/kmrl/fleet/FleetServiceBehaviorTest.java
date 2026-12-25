package com.kce.kmrl.fleet;

import com.kce.kmrl.fleet.client.MaintenanceServiceClient;
import com.kce.kmrl.fleet.client.MaintenanceServiceClient.MaintenanceCheckResult;
import com.kce.kmrl.fleet.client.ScheduleServiceClient;
import com.kce.kmrl.fleet.client.ScheduleServiceClient.ScheduleCheckResult;
import com.kce.kmrl.fleet.client.ScheduleServiceClient.ScheduleTripsResult;
import com.kce.kmrl.fleet.config.FleetProperties;
import com.kce.kmrl.fleet.dto.FleetSummaryDto;
import com.kce.kmrl.fleet.dto.ScheduleTripDto;
import com.kce.kmrl.fleet.dto.TrackGroupDto;
import com.kce.kmrl.fleet.exception.DependentServiceUnavailableException;
import com.kce.kmrl.fleet.exception.InvalidRequestException;
import com.kce.kmrl.fleet.model.TrainAsset;
import com.kce.kmrl.fleet.model.TrainStatus;
import com.kce.kmrl.fleet.repository.AuditLedgerRepository;
import com.kce.kmrl.fleet.repository.TrainAssetRepository;
import com.kce.kmrl.fleet.service.DataInitializerService;
import com.kce.kmrl.fleet.service.FleetService;
import com.kce.kmrl.fleet.service.NightYardEnforcer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class FleetServiceBehaviorTest {

    private TrainAssetRepository trainRepository;
    private AuditLedgerRepository ledgerRepository;
    private MaintenanceServiceClient maintenanceClient;
    private ScheduleServiceClient scheduleClient;
    private FleetProperties properties;
    private FleetService fleetService;

    @BeforeEach
    void setUp() {
        trainRepository = mock(TrainAssetRepository.class);
        ledgerRepository = mock(AuditLedgerRepository.class);
        maintenanceClient = mock(MaintenanceServiceClient.class);
        scheduleClient = mock(ScheduleServiceClient.class);
        properties = new FleetProperties();
        fleetService = new FleetService(
                trainRepository,
                ledgerRepository,
                maintenanceClient,
                scheduleClient,
                mock(RestTemplate.class),
                properties,
                "http://approver-service:8088"
        );
    }

    private TrainAsset makeTrain(String id, String number, TrainStatus status) {
        TrainAsset t = new TrainAsset();
        t.setId(id);
        t.setTrainNumber(number);
        t.setStatus(status);
        t.setTotalMileageKm(100000);
        t.setHealthIndex(95);
        return t;
    }

    @Test
    void emptyDatabaseReturnsEmptyWithoutAutoSeedingOnReads() {
        when(trainRepository.findAll()).thenReturn(Collections.emptyList());
        when(maintenanceClient.fetchActiveMaintenanceTrains())
                .thenReturn(MaintenanceCheckResult.available(Collections.emptySet()));

        FleetSummaryDto summary = fleetService.getFleetSummary();
        List<TrackGroupDto> groups = fleetService.getYardTrackGroups();
        List<TrainAsset> standby = fleetService.getStandbyTrains();

        assertEquals(0, summary.getTotal());
        assertEquals(0, summary.getActive());
        assertEquals(0, summary.getStandby());
        assertEquals(0, summary.getMaintenance());
        assertEquals(3, groups.size());
        assertTrue(groups.stream().allMatch(g -> g.getTrains().isEmpty()));
        assertTrue(standby.isEmpty());
        verify(trainRepository, never()).save(any());
        verify(trainRepository, never()).saveAll(anyIterable());
    }

    @Test
    void demoSeederSkipsWhenDisabledAndPreservesExistingWhenForceFalse() {
        DataInitializerService seeder = new DataInitializerService(trainRepository, ledgerRepository, properties);
        ReflectionTestUtils.setField(seeder, "activeProfiles", "test");

        properties.getSeed().setEnabled(false);
        seeder.run();
        verify(trainRepository, never()).saveAll(anyIterable());
        verify(trainRepository, never()).deleteAll();

        properties.getSeed().setEnabled(true);
        properties.getSeed().setForce(false);
        when(trainRepository.count()).thenReturn(5L);
        seeder.run();
        verify(trainRepository, never()).deleteAll();
        verify(trainRepository, never()).saveAll(anyIterable());

        when(trainRepository.count()).thenReturn(0L);
        properties.getSeed().setTrainCount(3);
        seeder.run();
        verify(trainRepository, times(1)).saveAll(argThat(items -> {
            int count = 0;
            for (TrainAsset ignored : items) count++;
            return count == 3;
        }));
    }

    @Test
    void readOperationsDoNotModifyDatabaseRecordsEvenWhenMaintenanceTicketsAreEmpty() {
        TrainAsset staleMaint = makeTrain("TS-01", "KMRL Set 01", TrainStatus.IN_MAINTENANCE);
        TrainAsset standby = makeTrain("TS-02", "KMRL Set 02", TrainStatus.STANDBY);
        when(trainRepository.findAll()).thenReturn(List.of(staleMaint, standby));
        when(maintenanceClient.fetchActiveMaintenanceTrains())
                .thenReturn(MaintenanceCheckResult.available(Collections.emptySet()));

        FleetSummaryDto summary = fleetService.getFleetSummary();
        fleetService.getYardTrackGroups();
        fleetService.getStandbyTrains();

        assertEquals(1, summary.getMaintenance());
        assertEquals(1, summary.getStandby());
        verify(trainRepository, never()).save(any());
        verify(trainRepository, never()).saveAll(anyIterable());
    }

    @Test
    void reconciliationSkipsWhenMaintenanceServiceUnavailableAndReconcilesWhenAvailableEmpty() {
        TrainAsset staleMaint = makeTrain("TS-01", "KMRL Set 01", TrainStatus.IN_MAINTENANCE);
        when(trainRepository.findByStatus(TrainStatus.IN_MAINTENANCE)).thenReturn(List.of(staleMaint));
        when(trainRepository.save(any(TrainAsset.class))).thenAnswer(inv -> inv.getArgument(0));

        // Unavailable: must NOT move out of IN_MAINTENANCE
        when(maintenanceClient.fetchActiveMaintenanceTrains()).thenReturn(MaintenanceCheckResult.unavailable());
        int reconciledUnavailable = fleetService.reconcileStaleMaintenanceTrains();
        assertEquals(0, reconciledUnavailable);
        assertEquals(TrainStatus.IN_MAINTENANCE, staleMaint.getStatus());
        verify(trainRepository, never()).save(any());

        // Available & empty: safe to reconcile to STANDBY
        when(maintenanceClient.fetchActiveMaintenanceTrains())
                .thenReturn(MaintenanceCheckResult.available(Collections.emptySet()));
        int reconciledAvailable = fleetService.reconcileStaleMaintenanceTrains();
        assertEquals(1, reconciledAvailable);
        assertEquals(TrainStatus.STANDBY, staleMaint.getStatus());
        verify(trainRepository, times(1)).save(staleMaint);
    }

    @Test
    void availabilityFailsSafelyWhenMaintenanceOrScheduleUnavailable() {
        TrainAsset train = makeTrain("TS-01", "KMRL Set 01", TrainStatus.STANDBY);
        when(trainRepository.findById("TS-01")).thenReturn(Optional.of(train));

        when(maintenanceClient.fetchActiveMaintenanceTrains()).thenReturn(MaintenanceCheckResult.unavailable());
        assertFalse(fleetService.isTrainAvailable("TS-01", "08:00", "08:45"));

        when(maintenanceClient.fetchActiveMaintenanceTrains())
                .thenReturn(MaintenanceCheckResult.available(Collections.emptySet()));
        when(scheduleClient.fetchTripsForDate(any(LocalDate.class)))
                .thenReturn(ScheduleTripsResult.unavailable());
        assertFalse(fleetService.isTrainAvailable("TS-01", "08:00", "08:45"));
    }

    @Test
    void availabilityRejectsInvalidIntervals() {
        assertThrows(InvalidRequestException.class,
                () -> fleetService.isTrainAvailable("TS-01", "10:00", "09:00"));
        assertThrows(InvalidRequestException.class,
                () -> fleetService.isTrainAvailable("TS-01", "10:00", "10:00"));
        assertThrows(InvalidRequestException.class,
                () -> fleetService.isTrainAvailable("TS-01", "not-a-time", "10:00"));
        assertThrows(InvalidRequestException.class,
                () -> fleetService.isTrainAvailable("TS-01", "", "10:00"));
    }

    @Test
    void availabilityChecksScheduleOverlapAndIgnoresCompletedOrCancelledTrips() {
        TrainAsset train = makeTrain("TS-01", "KMRL Set 01", TrainStatus.STANDBY);
        when(trainRepository.findById("TS-01")).thenReturn(Optional.of(train));
        when(maintenanceClient.fetchActiveMaintenanceTrains())
                .thenReturn(MaintenanceCheckResult.available(Collections.emptySet()));

        ScheduleTripDto activeTrip = new ScheduleTripDto();
        activeTrip.setTripCode("RUN-01");
        activeTrip.setAssignedTrainId("TS-01");
        activeTrip.setStatus("PLANNED");
        activeTrip.setStartMinutes(8 * 60);      // 08:00
        activeTrip.setEndMinutes(8 * 60 + 45);   // 08:45

        ScheduleTripDto cancelledTrip = new ScheduleTripDto();
        cancelledTrip.setTripCode("RUN-02");
        cancelledTrip.setAssignedTrainId("TS-01");
        cancelledTrip.setStatus("CANCELLED");
        cancelledTrip.setStartMinutes(10 * 60);  // 10:00
        cancelledTrip.setEndMinutes(10 * 60 + 45);

        when(scheduleClient.fetchTripsForDate(any(LocalDate.class)))
                .thenReturn(ScheduleTripsResult.available(List.of(activeTrip, cancelledTrip)));

        // Overlaps 08:00-08:45
        assertFalse(fleetService.isTrainAvailable("TS-01", "08:15", "09:00"));
        // Non-overlapping window
        assertTrue(fleetService.isTrainAvailable("TS-01", "09:00", "09:45"));
        // Overlaps only a CANCELLED trip -> still available
        assertTrue(fleetService.isTrainAvailable("TS-01", "10:00", "10:45"));
    }

    @Test
    void nightYardEnforcerSkipsWhenScheduleUnavailableAndReleasesFinishedWhenScheduleAvailable() {
        TrainAsset activeTrain = makeTrain("TS-01", "KMRL Set 01", TrainStatus.IN_SERVICE);
        TrainAsset finishedTrain = makeTrain("TS-02", "KMRL Set 02", TrainStatus.IN_SERVICE);
        FleetService mockFleetService = mock(FleetService.class);
        NightYardEnforcer enforcer = new NightYardEnforcer(
                trainRepository, mockFleetService, scheduleClient, properties);

        when(trainRepository.findByStatus(TrainStatus.IN_SERVICE))
                .thenReturn(List.of(activeTrain, finishedTrain));

        // 1. Schedule unavailable at 23:30 -> must NOT flip any train to STANDBY
        when(scheduleClient.findInProgressTrainIdsResult()).thenReturn(ScheduleCheckResult.unavailable());
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                enforcer, "enforceNightMaintenanceWindowAt", LocalTime.of(23, 30));
        verify(mockFleetService, never()).updateTrainStatus(anyString(), any());

        // 2. Schedule available with TS-01 active -> only TS-02 moves to STANDBY
        when(scheduleClient.findInProgressTrainIdsResult())
                .thenReturn(ScheduleCheckResult.available(Set.of("TS-01")));
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                enforcer, "enforceNightMaintenanceWindowAt", LocalTime.of(23, 30));
        verify(mockFleetService, never()).updateTrainStatus("TS-01", TrainStatus.STANDBY);
        verify(mockFleetService, times(1)).updateTrainStatus("TS-02", TrainStatus.STANDBY);

        // 3. Schedule available and empty -> both move to STANDBY
        reset(mockFleetService);
        when(scheduleClient.findInProgressTrainIdsResult())
                .thenReturn(ScheduleCheckResult.available(Collections.emptySet()));
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                enforcer, "enforceNightMaintenanceWindowAt", LocalTime.of(23, 30));
        verify(mockFleetService, times(1)).updateTrainStatus("TS-01", TrainStatus.STANDBY);
        verify(mockFleetService, times(1)).updateTrainStatus("TS-02", TrainStatus.STANDBY);
    }

    @Test
    void readEndpointsFailWithServiceUnavailableWhenMaintenanceServiceDown() {
        TrainAsset standby = makeTrain("TS-01", "KMRL Set 01", TrainStatus.STANDBY);
        when(trainRepository.findAll()).thenReturn(List.of(standby));
        when(maintenanceClient.fetchActiveMaintenanceTrains())
                .thenReturn(MaintenanceCheckResult.unavailable());

        assertThrows(DependentServiceUnavailableException.class, () -> fleetService.getFleetSummary());
        assertThrows(DependentServiceUnavailableException.class, () -> fleetService.getYardTrackGroups());
        assertThrows(DependentServiceUnavailableException.class, () -> fleetService.getStandbyTrains());
        verify(trainRepository, never()).save(any());
    }

    @Test
    void exactTrainIdentifierMatchingPreventsSubstringOrDigitCollisions() {
        TrainAsset ts01 = makeTrain("TS-01", "KMRL Set 01", TrainStatus.STANDBY);
        TrainAsset ts010 = makeTrain("TS-010", "KMRL Set 010", TrainStatus.STANDBY);

        when(trainRepository.findAll()).thenReturn(List.of(ts01, ts010));
        when(maintenanceClient.fetchActiveMaintenanceTrains())
                .thenReturn(MaintenanceCheckResult.available(Set.of("TS-010")));

        FleetSummaryDto summary = fleetService.getFleetSummary();
        List<TrainAsset> standby = fleetService.getStandbyTrains();

        assertEquals(1, summary.getMaintenance());
        assertEquals(1, summary.getStandby());
        assertEquals(1, standby.size());
        assertEquals("TS-01", standby.get(0).getId());
    }

    @Test
    void availabilityRejectsMixedDateTimeAndTimeOnlyInputs() {
        assertThrows(InvalidRequestException.class,
                () -> fleetService.isTrainAvailable("TS-01", "2026-12-02T08:00:00", "09:00"));
        assertThrows(InvalidRequestException.class,
                () -> fleetService.isTrainAvailable("TS-01", "08:00", "2026-12-02T09:00:00"));
    }

    @Test
    void availabilityHandlesCrossMidnightIsoWindowsAcrossBothDates() {
        TrainAsset train = makeTrain("TS-01", "KMRL Set 01", TrainStatus.STANDBY);
        when(trainRepository.findById("TS-01")).thenReturn(Optional.of(train));
        when(maintenanceClient.fetchActiveMaintenanceTrains())
                .thenReturn(MaintenanceCheckResult.available(Collections.emptySet()));

        LocalDate day1 = LocalDate.of(2026, 12, 2);
        LocalDate day2 = LocalDate.of(2026, 12, 3);

        // Clear on day1, conflicting early-morning trip on day2 (00:30 - 01:15)
        ScheduleTripDto earlyDay2Trip = new ScheduleTripDto();
        earlyDay2Trip.setTripCode("RUN-NIGHT");
        earlyDay2Trip.setAssignedTrainId("TS-01");
        earlyDay2Trip.setStatus("PLANNED");
        earlyDay2Trip.setStartMinutes(30);
        earlyDay2Trip.setEndMinutes(75);

        when(scheduleClient.fetchTripsForDate(day1))
                .thenReturn(ScheduleTripsResult.available(Collections.emptyList()));
        when(scheduleClient.fetchTripsForDate(day2))
                .thenReturn(ScheduleTripsResult.available(List.of(earlyDay2Trip)));

        assertFalse(fleetService.isTrainAvailable("TS-01", "2026-12-02T23:30:00", "2026-12-03T01:00:00"));

        // When day2 is clear too, cross-midnight window is available
        when(scheduleClient.fetchTripsForDate(day2))
                .thenReturn(ScheduleTripsResult.available(Collections.emptyList()));
        assertTrue(fleetService.isTrainAvailable("TS-01", "2026-12-02T23:30:00", "2026-12-03T01:00:00"));
    }

    @Test
    void availabilityIgnoresRejectedAndMissedOverlappingTrips() {
        TrainAsset train = makeTrain("TS-01", "KMRL Set 01", TrainStatus.STANDBY);
        when(trainRepository.findById("TS-01")).thenReturn(Optional.of(train));
        when(maintenanceClient.fetchActiveMaintenanceTrains())
                .thenReturn(MaintenanceCheckResult.available(Collections.emptySet()));

        ScheduleTripDto rejectedTrip = new ScheduleTripDto();
        rejectedTrip.setTripCode("RUN-REJ");
        rejectedTrip.setAssignedTrainId("TS-01");
        rejectedTrip.setStatus("REJECTED");
        rejectedTrip.setStartMinutes(8 * 60);
        rejectedTrip.setEndMinutes(8 * 60 + 45);

        ScheduleTripDto missedTrip = new ScheduleTripDto();
        missedTrip.setTripCode("RUN-MIS");
        missedTrip.setAssignedTrainId("TS-01");
        missedTrip.setStatus("MISSED");
        missedTrip.setStartMinutes(10 * 60);
        missedTrip.setEndMinutes(10 * 60 + 45);

        when(scheduleClient.fetchTripsForDate(any(LocalDate.class)))
                .thenReturn(ScheduleTripsResult.available(List.of(rejectedTrip, missedTrip)));

        assertTrue(fleetService.isTrainAvailable("TS-01", "08:00", "08:45"));
        assertTrue(fleetService.isTrainAvailable("TS-01", "10:00", "10:45"));
    }
}
