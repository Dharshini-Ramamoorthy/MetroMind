package com.kce.kmrl.schedule;

import com.kce.kmrl.schedule.client.ForecastClient;
import com.kce.kmrl.schedule.client.ResilientFleetClient;
import com.kce.kmrl.schedule.client.ResilientMaintenanceClient;
import com.kce.kmrl.schedule.client.ResilientMaintenanceClient.MaintenanceCheckResult;
import com.kce.kmrl.schedule.dto.StatusUpdateRequest;
import com.kce.kmrl.schedule.dto.TrainAssetDto;
import com.kce.kmrl.schedule.exception.DependentServiceUnavailableException;
import com.kce.kmrl.schedule.model.ScheduleTrip;
import com.kce.kmrl.schedule.model.TripStatus;
import com.kce.kmrl.schedule.repository.ScheduleTripRepository;
import com.kce.kmrl.schedule.service.DataInitializerService;
import com.kce.kmrl.schedule.service.DynamicScheduleEngine;
import com.kce.kmrl.schedule.service.ScheduleGenerationLockService;
import com.kce.kmrl.schedule.service.ScheduleSafetyValidator;
import com.kce.kmrl.schedule.service.ScheduleService;
import com.kce.kmrl.schedule.service.ServiceDayProfileResolver;
import com.kce.kmrl.schedule.service.TrainAssignmentService;
import com.kce.kmrl.schedule.util.TimeUtil;
import com.mongodb.client.result.DeleteResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClient;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ScheduleLifecycleAuditTest {

    @AfterEach
    void restoreClock() {
        TimeUtil.resetClock();
    }

    private void setFixedKolkataTime(LocalDate date, int hour, int minute) {
        setFixedKolkataTime(date, hour, minute, 0);
    }

    private void setFixedKolkataTime(LocalDate date, int hour, int minute, int second) {
        Instant instant = LocalDateTime.of(date, java.time.LocalTime.of(hour, minute, second))
                .atZone(TimeUtil.KOLKATA)
                .toInstant();
        TimeUtil.setClock(Clock.fixed(instant, TimeUtil.KOLKATA));
    }

    private ScheduleSafetyValidator buildValidator() {
        ScheduleSafetyValidator validator = new ScheduleSafetyValidator();
        ReflectionTestUtils.setField(validator, "minDepartureHeadwaySeconds", 420);
        ReflectionTestUtils.setField(validator, "minArrivalHeadwaySeconds", 420);
        ReflectionTestUtils.setField(validator, "minSectionSeparationSeconds", 120);
        ReflectionTestUtils.setField(validator, "minTurnaroundMinutes", 3);
        ReflectionTestUtils.setField(validator, "minDwellMinutes", 2);
        ReflectionTestUtils.setField(validator, "maxTerminalIdleMinutes", 60);
        ReflectionTestUtils.setField(validator, "minRepositionMinutes", 45);
        return validator;
    }

    private ScheduleService buildScheduleService(
            ScheduleTripRepository repo,
            ResilientFleetClient fleet,
            ResilientMaintenanceClient maint,
            ForecastClient forecast) {
        ScheduleSafetyValidator validator = buildValidator();
        TrainAssignmentService assignService = new TrainAssignmentService(fleet, maint, validator);
        ReflectionTestUtils.setField(assignService, "minReserveTrains", 0);
        ReflectionTestUtils.setField(assignService, "configuredTotalFleetSize", 6);

        MongoTemplate mongo = mock(MongoTemplate.class);
        when(mongo.remove(any(Query.class), anyString())).thenReturn(DeleteResult.acknowledged(1));
        ScheduleGenerationLockService lockService = new ScheduleGenerationLockService(mongo);
        ReflectionTestUtils.setField(lockService, "lockTtlSeconds", 120);

        ScheduleService service = new ScheduleService(
                repo, mock(DynamicScheduleEngine.class), fleet, maint, forecast,
                new ServiceDayProfileResolver("", ""), RestClient.builder());
        ReflectionTestUtils.setField(service, "safetyValidator", validator);
        ReflectionTestUtils.setField(service, "trainAssignmentService", assignService);
        ReflectionTestUtils.setField(service, "generationLockService", lockService);
        ReflectionTestUtils.setField(service, "defaultWeather", "Clear");
        ReflectionTestUtils.setField(service, "fallbackPeakFleet", 6);
        ReflectionTestUtils.setField(service, "fallbackPeakSlotFleet", 4);
        ReflectionTestUtils.setField(service, "fallbackOffpeakSlotFleet", 3);
        ReflectionTestUtils.setField(service, "tripDurationMinutes", 45);
        return service;
    }

    @Test
    void generateTodayAt9AmCreatesOnlyFutureProposedTrips() {
        LocalDate date = LocalDate.now(TimeUtil.KOLKATA);
        setFixedKolkataTime(date, 9, 0, 30);
        String today = TimeUtil.today();

        ScheduleTripRepository repo = mock(ScheduleTripRepository.class);
        ResilientFleetClient fleet = mock(ResilientFleetClient.class);
        ResilientMaintenanceClient maint = mock(ResilientMaintenanceClient.class);
        ForecastClient forecast = mock(ForecastClient.class);

        List<TrainAssetDto> trains = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            TrainAssetDto t = new TrainAssetDto();
            t.setId("TS-0" + i);
            t.setTrainNumber("KMRL-0" + i);
            t.setStatus("STANDBY");
            t.setTotalMileageKm(10000 + i * 100);
            trains.add(t);
        }

        when(repo.findByServiceDate(today)).thenReturn(Collections.emptyList());
        when(repo.saveAll(anyList())).thenAnswer(inv -> inv.getArgument(0));
        when(fleet.getAvailableTrains()).thenReturn(trains);
        when(fleet.checkTrainAvailability(anyString(), anyString(), anyString(), any())).thenReturn(true);
        when(fleet.checkTrainAvailability(anyString(), anyString(), anyString(), any(), eq(today))).thenReturn(true);
        when(maint.fetchActiveMaintenanceTrains(today)).thenReturn(MaintenanceCheckResult.available(Collections.emptySet()));
        when(forecast.getDailyProfile(eq(date), eq(false), eq(false), eq("Clear"))).thenReturn(Collections.emptyMap());

        ScheduleService service = buildScheduleService(repo, fleet, maint, forecast);
        List<ScheduleTrip> generated = service.generateFullDayScheduleForDate(today, "OC");

        assertFalse(generated.isEmpty());
        for (ScheduleTrip trip : generated) {
            assertTrue(trip.getStartMinutes() >= 9 * 60 + 1,
                    "Trip " + trip.getTripCode() + " started before the first full minute after the 09:00:30 Generate click: " + trip.getStartMinutes());
            assertEquals(TripStatus.PROPOSED, trip.getStatus(),
                    "Generated trip " + trip.getTripCode() + " must be PROPOSED");
        }
        verify(fleet, never()).updateTrainStatus(anyString(), eq("IN_SERVICE"));
    }

    @Test
    void sadaApprovalAt930MarksPastDepartureMissedAndFutureDeparturePlanned() {
        LocalDate date = LocalDate.now(TimeUtil.KOLKATA);
        setFixedKolkataTime(date, 9, 30, 30);
        String today = TimeUtil.today();

        ScheduleTrip pastProposal = new ScheduleTrip();
        pastProposal.setId("TR-PAST");
        pastProposal.setTripCode("RUN-0915");
        pastProposal.setServiceDate(today);
        pastProposal.setRouteName("Aluva to Thrippunithura");
        pastProposal.setStartMinutes(9 * 60 + 15);
        pastProposal.setEndMinutes(10 * 60);
        pastProposal.setStartTime("09:15 AM");
        pastProposal.setEndTime("10:00 AM");
        pastProposal.setAssignedTrainId("TS-01");
        pastProposal.setStatus(TripStatus.PROPOSED);

        ScheduleTrip proposalAtApprovalMinute = new ScheduleTrip();
        proposalAtApprovalMinute.setId("TR-AT-APPROVAL-MINUTE");
        proposalAtApprovalMinute.setTripCode("RUN-0930");
        proposalAtApprovalMinute.setServiceDate(today);
        proposalAtApprovalMinute.setRouteName("Aluva to Thrippunithura");
        proposalAtApprovalMinute.setStartMinutes(9 * 60 + 30);
        proposalAtApprovalMinute.setEndMinutes(10 * 60 + 15);
        proposalAtApprovalMinute.setStartTime("09:30 AM");
        proposalAtApprovalMinute.setEndTime("10:15 AM");
        proposalAtApprovalMinute.setAssignedTrainId("TS-03");
        proposalAtApprovalMinute.setStatus(TripStatus.PROPOSED);

        ScheduleTrip futureProposal = new ScheduleTrip();
        futureProposal.setId("TR-FUT");
        futureProposal.setTripCode("RUN-1000");
        futureProposal.setServiceDate(today);
        futureProposal.setRouteName("Thrippunithura to Aluva");
        futureProposal.setStartMinutes(10 * 60);
        futureProposal.setEndMinutes(10 * 60 + 45);
        futureProposal.setStartTime("10:00 AM");
        futureProposal.setEndTime("10:45 AM");
        futureProposal.setAssignedTrainId("TS-02");
        futureProposal.setStatus(TripStatus.PROPOSED);

        ScheduleTripRepository repo = mock(ScheduleTripRepository.class);
        ResilientFleetClient fleet = mock(ResilientFleetClient.class);
        ResilientMaintenanceClient maint = mock(ResilientMaintenanceClient.class);
        TrainAssetDto ts02 = new TrainAssetDto();
        ts02.setId("TS-02");
        ts02.setTrainNumber("KMRL-02");
        ts02.setStatus("STANDBY");
        when(repo.findByServiceDate(today)).thenReturn(List.of(pastProposal, proposalAtApprovalMinute, futureProposal));
        when(repo.saveAll(anyList())).thenAnswer(inv -> inv.getArgument(0));
        when(fleet.getAvailableTrains()).thenReturn(List.of(ts02));
        when(fleet.checkTrainAvailability(anyString(), anyString(), anyString(), any(), eq(today))).thenReturn(true);
        when(maint.fetchActiveMaintenanceTrains(today)).thenReturn(MaintenanceCheckResult.available(Collections.emptySet()));
        when(maint.findTrainsWithActiveTickets(today)).thenReturn(Collections.emptySet());

        ScheduleService service = buildScheduleService(
                repo, fleet, maint, mock(ForecastClient.class));

        int approvedCount = service.approveDaySchedule(today);
        assertEquals(1, approvedCount);
        assertEquals(TripStatus.MISSED, pastProposal.getStatus());
        assertEquals(TripStatus.MISSED, proposalAtApprovalMinute.getStatus(),
                "A departure in the current minute is already past when SADA approves at :30 seconds.");
        assertEquals(TripStatus.PLANNED, futureProposal.getStatus());
    }

    @Test
    void plannedTripAutomaticallyActivatesAtDepartureAndActiveTripCompletesAtEnd() {
        LocalDate date = LocalDate.now(TimeUtil.KOLKATA);
        setFixedKolkataTime(date, 10, 0);
        String today = TimeUtil.today();

        ScheduleTrip plannedAt10 = new ScheduleTrip();
        plannedAt10.setId("TR-P10");
        plannedAt10.setTripCode("RUN-1000");
        plannedAt10.setRouteName("Aluva to Thrippunithura");
        plannedAt10.setServiceDate(today);
        plannedAt10.setStartMinutes(10 * 60);
        plannedAt10.setEndMinutes(10 * 60 + 45);
        plannedAt10.setStartTime("10:00 AM");
        plannedAt10.setEndTime("10:45 AM");
        plannedAt10.setStatus(TripStatus.PLANNED);
        plannedAt10.setAssignedTrainId("TS-01");
        plannedAt10.setAssignedTrainName("KMRL-01");

        ScheduleTrip activePastEnd = new ScheduleTrip();
        activePastEnd.setId("TR-ACT");
        activePastEnd.setTripCode("RUN-0900");
        activePastEnd.setRouteName("Thrippunithura to Aluva");
        activePastEnd.setServiceDate(today);
        activePastEnd.setStartMinutes(9 * 60);
        activePastEnd.setEndMinutes(9 * 60 + 45);
        activePastEnd.setStatus(TripStatus.ACTIVE);
        activePastEnd.setAssignedTrainId("TS-02");
        activePastEnd.setAssignedTrainName("KMRL-02");

        ScheduleTripRepository repo = mock(ScheduleTripRepository.class);
        ResilientFleetClient fleet = mock(ResilientFleetClient.class);
        ResilientMaintenanceClient maintenance = mock(ResilientMaintenanceClient.class);
        MongoTemplate mongo = mock(MongoTemplate.class);

        when(repo.findByServiceDate(today)).thenReturn(List.of(plannedAt10, activePastEnd));
        when(maintenance.hasOpenTicket(anyString(), anyString(), eq(today))).thenReturn(false);
        when(fleet.checkTrainAvailability("TS-01", "10:00 AM", "10:45 AM", "TR-P10", today)).thenReturn(true);
        when(fleet.updateTrainStatus("TS-01", "IN_SERVICE")).thenReturn(true);
        when(fleet.updateTrainStatus("TS-02", "STANDBY")).thenReturn(true);
        when(mongo.findAndModify(any(Query.class), any(Update.class),
                any(FindAndModifyOptions.class), eq(ScheduleTrip.class)))
                .thenReturn(plannedAt10)
                .thenReturn(activePastEnd);

        DynamicScheduleEngine engine = new DynamicScheduleEngine(
                repo, fleet, maintenance, buildValidator(), mongo);

        engine.evaluateDynamicTrips();

        assertEquals(TripStatus.ACTIVE, plannedAt10.getStatus(),
                "A planned trip must automatically become ACTIVE at departure.");
        assertEquals(TripStatus.COMPLETED, activePastEnd.getStatus(),
                "An active trip must automatically become COMPLETED at its scheduled end.");
        verify(fleet).updateTrainStatus("TS-01", "IN_SERVICE");
        verify(fleet).assignTrainDuty("TS-01", "RUN-1000", "Aluva to Thrippunithura");
        verify(fleet).updateTrainStatus("TS-02", "STANDBY");

        // Repeated polling must not duplicate already-claimed transitions.
        engine.evaluateDynamicTrips();
        verify(mongo, times(2)).findAndModify(any(Query.class), any(Update.class),
                any(FindAndModifyOptions.class), eq(ScheduleTrip.class));
    }

    @Test
    void explicitOcDispatchAndCompletionUpdateFleetAndRejectUnauthorizedOrUnavailable() {
        LocalDate date = LocalDate.now(TimeUtil.KOLKATA);
        setFixedKolkataTime(date, 9, 55);
        String today = TimeUtil.today();

        ScheduleTrip plannedTrip = new ScheduleTrip();
        plannedTrip.setId("TR-DISP");
        plannedTrip.setTripCode("RUN-1000");
        plannedTrip.setRouteName("Aluva to Thrippunithura");
        plannedTrip.setServiceDate(today);
        plannedTrip.setStartMinutes(10 * 60);
        plannedTrip.setEndMinutes(10 * 60 + 45);
        plannedTrip.setStartTime("10:00 AM");
        plannedTrip.setEndTime("10:45 AM");
        plannedTrip.setAssignedTrainId("TS-01");
        plannedTrip.setAssignedTrainName("KMRL-01");
        plannedTrip.setStatus(TripStatus.PLANNED);

        ScheduleTripRepository repo = mock(ScheduleTripRepository.class);
        ResilientFleetClient fleet = mock(ResilientFleetClient.class);
        ResilientMaintenanceClient maint = mock(ResilientMaintenanceClient.class);

        when(repo.findById("TR-DISP")).thenReturn(Optional.of(plannedTrip));
        when(repo.save(any(ScheduleTrip.class))).thenAnswer(inv -> inv.getArgument(0));
        when(maint.hasOpenTicket("TS-01", "KMRL-01", today)).thenReturn(false);
        when(fleet.checkTrainAvailability("TS-01", "10:00 AM", "10:45 AM", "TR-DISP", today)).thenReturn(true);

        ScheduleService service = buildScheduleService(repo, fleet, maint, mock(ForecastClient.class));

        StatusUpdateRequest dispatchReq = new StatusUpdateRequest();
        dispatchReq.setStatus("ACTIVE");
        assertThrows(IllegalStateException.class, () -> service.updateTripStatus("TR-DISP", dispatchReq, "ROLE_SADA"));
        assertThrows(IllegalStateException.class, () -> service.updateTripStatus("TR-DISP", dispatchReq, null));
        assertEquals(TripStatus.PLANNED, plannedTrip.getStatus());

        // Fleet update failure aborts dispatch without leaving trip ACTIVE
        when(fleet.updateTrainStatus("TS-01", "IN_SERVICE")).thenReturn(false);
        assertThrows(DependentServiceUnavailableException.class,
                () -> service.updateTripStatus("TR-DISP", dispatchReq, "ROLE_OC"));
        assertEquals(TripStatus.PLANNED, plannedTrip.getStatus());

        // Valid OC dispatch marks ACTIVE and sets train IN_SERVICE
        when(fleet.updateTrainStatus("TS-01", "IN_SERVICE")).thenReturn(true);
        ScheduleTrip dispatched = service.updateTripStatus("TR-DISP", dispatchReq, "ROLE_OC");
        assertEquals(TripStatus.ACTIVE, dispatched.getStatus());
        verify(fleet, times(2)).updateTrainStatus("TS-01", "IN_SERVICE");

        // Unauthorized completion rejected
        StatusUpdateRequest completeReq = new StatusUpdateRequest();
        completeReq.setStatus("COMPLETED");
        assertThrows(IllegalStateException.class, () -> service.updateTripStatus("TR-DISP", completeReq, "ROLE_SADA"));
        assertEquals(TripStatus.ACTIVE, plannedTrip.getStatus());

        // Valid OC completion sets COMPLETED and returns train to STANDBY
        when(fleet.updateTrainStatus("TS-01", "STANDBY")).thenReturn(true);
        ScheduleTrip completed = service.updateTripStatus("TR-DISP", completeReq, "ROLE_OC");
        assertEquals(TripStatus.COMPLETED, completed.getStatus());
        verify(fleet, times(1)).updateTrainStatus("TS-01", "STANDBY");
    }

    @Test
    void restartDoesNotMarkElapsedPlannedTripsMissedBeforeLifecycleSchedulerRuns() {
        LocalDate date = LocalDate.now(TimeUtil.KOLKATA);
        setFixedKolkataTime(date, 11, 0);
        String today = TimeUtil.today();

        ScheduleTrip elapsedPlanned = new ScheduleTrip();
        elapsedPlanned.setId("TR-U1");
        elapsedPlanned.setServiceDate(today);
        elapsedPlanned.setStartMinutes(10 * 60);
        elapsedPlanned.setEndMinutes(10 * 60 + 45);
        elapsedPlanned.setStatus(TripStatus.PLANNED);

        ScheduleTrip active = new ScheduleTrip();
        active.setId("TR-A1");
        active.setServiceDate(today);
        active.setStartMinutes(9 * 60);
        active.setEndMinutes(9 * 60 + 45);
        active.setStatus(TripStatus.ACTIVE);

        ScheduleTripRepository repo = mock(ScheduleTripRepository.class);
        when(repo.findByServiceDate(today)).thenReturn(List.of(elapsedPlanned, active));

        DataInitializerService initializer = new DataInitializerService(repo);
        initializer.run();

        assertEquals(TripStatus.PLANNED, elapsedPlanned.getStatus(),
                "Startup must leave lifecycle transitions to the scheduled evaluator.");
        assertEquals(TripStatus.ACTIVE, active.getStatus());
        verify(repo, never()).saveAll(anyList());
    }
}
