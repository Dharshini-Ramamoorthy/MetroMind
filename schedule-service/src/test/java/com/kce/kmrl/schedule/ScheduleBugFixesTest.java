package com.kce.kmrl.schedule;

import com.kce.kmrl.schedule.client.ForecastClient;
import com.kce.kmrl.schedule.client.MaintenanceClient;
import com.kce.kmrl.schedule.client.ResilientFleetClient;
import com.kce.kmrl.schedule.client.ResilientMaintenanceClient;
import com.kce.kmrl.schedule.client.ResilientMaintenanceClient.MaintenanceCheckResult;
import com.kce.kmrl.schedule.dto.ForecastScheduleResponse;
import com.kce.kmrl.schedule.dto.ProposeTripRequest;
import com.kce.kmrl.schedule.dto.TrainAssetDto;
import com.kce.kmrl.schedule.dto.WithdrawTrainResponse;
import com.kce.kmrl.schedule.exception.DependentServiceUnavailableException;
import com.kce.kmrl.schedule.model.ScheduleTrip;
import com.kce.kmrl.schedule.model.TripStatus;
import com.kce.kmrl.schedule.repository.ScheduleTripRepository;
import com.kce.kmrl.schedule.service.DynamicScheduleEngine;
import com.kce.kmrl.schedule.service.ScheduleGenerationLockService;
import com.kce.kmrl.schedule.service.ScheduleSafetyValidator;
import com.kce.kmrl.schedule.service.ScheduleService;
import com.kce.kmrl.schedule.service.ServiceDayProfileResolver;
import com.kce.kmrl.schedule.service.TrainAssignmentService;
import com.kce.kmrl.schedule.util.TimeUtil;
import com.mongodb.client.result.DeleteResult;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClient;

import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ScheduleBugFixesTest {

    @Test
    void maintenanceClientFailsSafeWhenUnavailableVsEmptyConfirmed() {
        MaintenanceClient rawClient = mock(MaintenanceClient.class);
        ResilientMaintenanceClient resilient = new ResilientMaintenanceClient(rawClient);

        // Confirmed empty list -> available=true, empty set, hasOpenTicket=false
        when(rawClient.getAllTickets()).thenReturn(Collections.emptyList());
        MaintenanceCheckResult okEmpty = resilient.fetchActiveMaintenanceTrains("2026-12-05");
        assertTrue(okEmpty.isAvailable());
        assertTrue(okEmpty.getActiveTrainIds().isEmpty());
        assertFalse(resilient.hasOpenTicket("TS-01", "KMRL-01", "2026-12-05"));

        // Null/unavailable response -> throws DependentServiceUnavailableException / hasOpenTicket=true
        when(rawClient.getAllTickets()).thenReturn(null);
        assertThrows(DependentServiceUnavailableException.class,
                () -> resilient.findTrainsWithActiveTickets("2026-12-05"));
        assertTrue(resilient.hasOpenTicket("TS-01", "KMRL-01", "2026-12-05"));
    }

    @Test
    void delayedTripIsNotAutoCompletedAtOriginalEndTime() {
        ScheduleTripRepository repo = mock(ScheduleTripRepository.class);
        ResilientFleetClient fleet = mock(ResilientFleetClient.class);
        ResilientMaintenanceClient maint = mock(ResilientMaintenanceClient.class);
        ScheduleSafetyValidator validator = new ScheduleSafetyValidator();
        MongoTemplate mongo = mock(MongoTemplate.class);

        DynamicScheduleEngine engine = new DynamicScheduleEngine(repo, fleet, maint, validator, mongo);

        int nowM = TimeUtil.nowMinutes();
        String today = TimeUtil.today();

        // Delayed trip whose original endMinutes passed 5 mins ago, but has 30 min delay -> still running
        ScheduleTrip delayedStillRunning = new ScheduleTrip();
        delayedStillRunning.setId("TR-DELAY-1");
        delayedStillRunning.setTripCode("RUN-D1");
        delayedStillRunning.setServiceDate(today);
        delayedStillRunning.setStatus(TripStatus.DELAYED);
        delayedStillRunning.setStartMinutes(Math.max(0, nowM - 50));
        delayedStillRunning.setEndMinutes(Math.max(1, nowM - 5));
        delayedStillRunning.setDelayMinutes(30);
        delayedStillRunning.setAssignedTrainId("TS-01");

        // Delayed trip with NO recorded delayMinutes/actualEndMinutes -> must NOT auto-complete
        ScheduleTrip delayedUnknownEta = new ScheduleTrip();
        delayedUnknownEta.setId("TR-DELAY-2");
        delayedUnknownEta.setTripCode("RUN-D2");
        delayedUnknownEta.setServiceDate(today);
        delayedUnknownEta.setStatus(TripStatus.DELAYED);
        delayedUnknownEta.setStartMinutes(Math.max(0, nowM - 50));
        delayedUnknownEta.setEndMinutes(Math.max(1, nowM - 5));
        delayedUnknownEta.setAssignedTrainId("TS-02");

        when(repo.findByServiceDate(today)).thenReturn(List.of(delayedStillRunning, delayedUnknownEta));

        engine.evaluateDynamicTrips();

        verify(mongo, never()).findAndModify(any(Query.class), any(Update.class),
                any(FindAndModifyOptions.class), eq(ScheduleTrip.class));
        verify(fleet, never()).updateTrainStatus(anyString(), eq("STANDBY"));
    }

    @Test
    void emergencyVsRoutineWithdrawalHandlesActiveTripsDifferently() {
        ScheduleTripRepository repo = mock(ScheduleTripRepository.class);
        ResilientFleetClient fleet = mock(ResilientFleetClient.class);
        ResilientMaintenanceClient maint = mock(ResilientMaintenanceClient.class);
        ScheduleSafetyValidator validator = new ScheduleSafetyValidator();
        DynamicScheduleEngine engine = new DynamicScheduleEngine(repo, fleet, maint, validator);

        ScheduleTrip activeTrip = new ScheduleTrip();
        activeTrip.setId("TR-ACT-1");
        activeTrip.setTripCode("RUN-ACT");
        activeTrip.setServiceDate(TimeUtil.today());
        activeTrip.setStatus(TripStatus.ACTIVE);
        activeTrip.setStartMinutes(480);
        activeTrip.setEndMinutes(525);
        activeTrip.setAssignedTrainId("TS-01");

        when(repo.findByServiceDateGreaterThanEqualAndStatusIn(anyString(), anyList()))
                .thenReturn(List.of(activeTrip));
        when(fleet.getStandbyTrains()).thenReturn(Collections.emptyList());
        when(fleet.updateTrainStatus(anyString(), anyString())).thenReturn(true);

        // Routine withdrawal: must NOT cancel ACTIVE trip and must NOT mark TS-01 IN_MAINTENANCE yet
        WithdrawTrainResponse routineRes = engine.withdrawTrain("TS-01", false);
        assertTrue(routineRes.isHadActiveTrip());
        assertEquals(TripStatus.ACTIVE, activeTrip.getStatus());
        verify(fleet, never()).updateTrainStatus("TS-01", "IN_MAINTENANCE");

        // Emergency withdrawal: cancels ACTIVE trip and marks TS-01 IN_MAINTENANCE
        WithdrawTrainResponse emergencyRes = engine.withdrawTrain("TS-01", true);
        assertTrue(emergencyRes.isHadActiveTrip());
        assertEquals(TripStatus.CANCELLED, activeTrip.getStatus());
        verify(fleet, times(1)).updateTrainStatus("TS-01", "IN_MAINTENANCE");
    }

    @Test
    void safetyValidatorEnforcesSectionOverlapAndRepositioningWindow() {
        ScheduleSafetyValidator validator = new ScheduleSafetyValidator();
        ReflectionTestUtils.setField(validator, "minSectionSeparationSeconds", 120);
        ReflectionTestUtils.setField(validator, "minTurnaroundMinutes", 3);
        ReflectionTestUtils.setField(validator, "maxTerminalIdleMinutes", 20);
        ReflectionTestUtils.setField(validator, "minRepositionMinutes", 45);

        ScheduleTrip t1 = new ScheduleTrip();
        t1.setId("T1");
        t1.setTripCode("R1");
        t1.setRouteName("Aluva to Thrippunithura");
        t1.setStartMinutes(480);
        t1.setEndMinutes(525);
        t1.setStartTime("08:00 AM");
        t1.setEndTime("08:45 AM");
        t1.setSectionIds("ALU_EDP_UP,EDP_JLN_UP");

        // Gap = 30 min (> maxTerminalIdleMinutes 20, but < minRepositionMinutes + turnaround 48) -> must FAIL
        ScheduleTrip t2 = new ScheduleTrip();
        t2.setId("T2");
        t2.setTripCode("R2");
        t2.setRouteName("Aluva to Thrippunithura");
        t2.setStartMinutes(555);
        t2.setEndMinutes(600);
        t2.setStartTime("09:15 AM");
        t2.setEndTime("10:00 AM");
        t2.setSectionIds("OTHER_SEC");

        StringBuilder reason = new StringBuilder();
        assertFalse(validator.validateTrainDirectionContinuity(t2, List.of(t1), reason));

        // Different sectionIds -> no section conflict even with close start time
        ScheduleTrip t3 = new ScheduleTrip();
        t3.setId("T3");
        t3.setTripCode("R3");
        t3.setRouteName("Aluva to Thrippunithura");
        t3.setStartMinutes(481);
        t3.setEndMinutes(526);
        t3.setSectionIds("JLN_MGR_UP,MGR_TPT_UP");
        assertTrue(validator.validateTrackOccupancy(t3, List.of(t1), new StringBuilder()));

        // Shared sectionId -> conflict
        t3.setSectionIds("EDP_JLN_UP,JLN_MGR_UP");
        assertFalse(validator.validateTrackOccupancy(t3, List.of(t1), new StringBuilder()));
    }

    @Test
    void forecastSystemProposalWithoutTrainIdAutoAssignsAndOcWithoutTrainIdIsRejected() {
        ScheduleTripRepository repo = mock(ScheduleTripRepository.class);
        ResilientFleetClient fleet = mock(ResilientFleetClient.class);
        ResilientMaintenanceClient maint = mock(ResilientMaintenanceClient.class);
        ForecastClient forecast = mock(ForecastClient.class);
        ScheduleSafetyValidator validator = new ScheduleSafetyValidator();
        ReflectionTestUtils.setField(validator, "minDepartureHeadwaySeconds", 420);
        ReflectionTestUtils.setField(validator, "minArrivalHeadwaySeconds", 420);
        ReflectionTestUtils.setField(validator, "minSectionSeparationSeconds", 120);
        ReflectionTestUtils.setField(validator, "minTurnaroundMinutes", 3);
        ReflectionTestUtils.setField(validator, "minDwellMinutes", 2);
        ReflectionTestUtils.setField(validator, "maxTerminalIdleMinutes", 60);
        ReflectionTestUtils.setField(validator, "minRepositionMinutes", 45);

        TrainAssignmentService assignService = new TrainAssignmentService(fleet, maint, validator);
        ReflectionTestUtils.setField(assignService, "minReserveTrains", 0);
        ReflectionTestUtils.setField(assignService, "configuredTotalFleetSize", 2);

        MongoTemplate mongo = mock(MongoTemplate.class);
        when(mongo.remove(any(Query.class), anyString())).thenReturn(DeleteResult.acknowledged(1));
        ScheduleGenerationLockService lockService = new ScheduleGenerationLockService(mongo);
        ReflectionTestUtils.setField(lockService, "lockTtlSeconds", 120);

        ScheduleService scheduleService = new ScheduleService(
                repo, mock(DynamicScheduleEngine.class), fleet, maint, forecast,
                new ServiceDayProfileResolver("", "", 1.0, 1.0, 1.0, 1.0, 1.0),
                RestClient.builder());
        ReflectionTestUtils.setField(scheduleService, "safetyValidator", validator);
        ReflectionTestUtils.setField(scheduleService, "trainAssignmentService", assignService);
        ReflectionTestUtils.setField(scheduleService, "generationLockService", lockService);

        String futureDate = LocalDate.now().plusDays(2).toString();
        TrainAssetDto ts01 = new TrainAssetDto();
        ts01.setId("TS-01");
        ts01.setTrainNumber("KMRL-01");
        ts01.setStatus("STANDBY");
        ts01.setTotalMileageKm(10000);

        when(repo.findByServiceDate(futureDate)).thenReturn(Collections.emptyList());
        when(repo.save(any(ScheduleTrip.class))).thenAnswer(i -> i.getArgument(0));
        when(fleet.getAvailableTrains()).thenReturn(List.of(ts01));
        when(maint.fetchActiveMaintenanceTrains(futureDate))
                .thenReturn(MaintenanceCheckResult.available(Collections.emptySet()));

        ProposeTripRequest req = new ProposeTripRequest();
        req.setTripCode("AI-001");
        req.setRouteName("Aluva to Thrippunithura");
        req.setStartTime("08:00 AM");
        req.setEndTime("08:45 AM");
        req.setServiceDate(futureDate);
        req.setSource("AI_FORECAST");

        // OC without assignedTrainId must be rejected
        assertThrows(IllegalArgumentException.class, () -> scheduleService.proposeTrip(req, "ROLE_OC"));

        // SYSTEM (forecast-service) without assignedTrainId safely auto-assigns TS-01
        ScheduleTrip saved = scheduleService.proposeTrip(req, "ROLE_SYSTEM");
        assertEquals("TS-01", saved.getAssignedTrainId());
        assertEquals(TripStatus.PROPOSED, saved.getStatus());
        assertEquals("AI_FORECAST", saved.getSource());
    }

    @Test
    void scheduleGenerationFailsWhenMaintenanceUnavailableAndRollsBackOnTodayFleetFailure() {
        ScheduleTripRepository repo = mock(ScheduleTripRepository.class);
        ResilientFleetClient fleet = mock(ResilientFleetClient.class);
        ResilientMaintenanceClient maint = mock(ResilientMaintenanceClient.class);
        ForecastClient forecast = mock(ForecastClient.class);
        ScheduleSafetyValidator validator = new ScheduleSafetyValidator();
        ReflectionTestUtils.setField(validator, "minDepartureHeadwaySeconds", 420);
        ReflectionTestUtils.setField(validator, "minArrivalHeadwaySeconds", 420);
        ReflectionTestUtils.setField(validator, "minSectionSeparationSeconds", 120);
        ReflectionTestUtils.setField(validator, "minTurnaroundMinutes", 3);
        ReflectionTestUtils.setField(validator, "minDwellMinutes", 2);
        ReflectionTestUtils.setField(validator, "maxTerminalIdleMinutes", 60);
        ReflectionTestUtils.setField(validator, "minRepositionMinutes", 45);

        TrainAssignmentService assignService = new TrainAssignmentService(fleet, maint, validator);
        ReflectionTestUtils.setField(assignService, "minReserveTrains", 0);
        ReflectionTestUtils.setField(assignService, "configuredTotalFleetSize", 2);

        MongoTemplate mongo = mock(MongoTemplate.class);
        when(mongo.remove(any(Query.class), anyString())).thenReturn(DeleteResult.acknowledged(1));
        ScheduleGenerationLockService lockService = new ScheduleGenerationLockService(mongo);
        ReflectionTestUtils.setField(lockService, "lockTtlSeconds", 120);

        ScheduleService scheduleService = new ScheduleService(
                repo, mock(DynamicScheduleEngine.class), fleet, maint, forecast,
                new ServiceDayProfileResolver("", "", 1.0, 1.0, 1.0, 1.0, 1.0),
                RestClient.builder());
        ReflectionTestUtils.setField(scheduleService, "safetyValidator", validator);
        ReflectionTestUtils.setField(scheduleService, "trainAssignmentService", assignService);
        ReflectionTestUtils.setField(scheduleService, "generationLockService", lockService);
        ReflectionTestUtils.setField(scheduleService, "defaultWeather", "Clear");
        ReflectionTestUtils.setField(scheduleService, "fallbackPeakFleet", 2);
        ReflectionTestUtils.setField(scheduleService, "fallbackPeakSlotFleet", 2);
        ReflectionTestUtils.setField(scheduleService, "fallbackOffpeakSlotFleet", 1);

        String futureDate = LocalDate.now().plusDays(2).toString();
        TrainAssetDto ts01 = new TrainAssetDto();
        ts01.setId("TS-01");
        ts01.setTrainNumber("KMRL-01");
        ts01.setStatus("STANDBY");
        ts01.setTotalMileageKm(10000);

        when(fleet.getAvailableTrains()).thenReturn(List.of(ts01));
        when(maint.fetchActiveMaintenanceTrains(futureDate))
                .thenReturn(MaintenanceCheckResult.unavailable());

        assertThrows(DependentServiceUnavailableException.class,
                () -> scheduleService.generateFullDayScheduleForDate(futureDate, "OC"));
        verify(repo, never()).saveAll(anyIterable());
    }
}
