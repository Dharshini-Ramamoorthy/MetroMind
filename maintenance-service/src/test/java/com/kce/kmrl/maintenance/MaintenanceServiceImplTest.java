package com.kce.kmrl.maintenance;

import com.kce.kmrl.dto.CertificateOfFitnessRequest;
import com.kce.kmrl.dto.CreateTicketRequest;
import com.kce.kmrl.dto.MaintenanceResponse;
import com.kce.kmrl.entity.Maintenance;
import com.kce.kmrl.entity.MaintenanceStatus;
import com.kce.kmrl.entity.RepairType;
import com.kce.kmrl.entity.TrainWithdrawalStatus;
import com.kce.kmrl.exception.DependentServiceUnavailableException;
import com.kce.kmrl.exception.InvalidRequestException;
import com.kce.kmrl.exception.TicketNotFoundException;
import com.kce.kmrl.exception.WithdrawalFailedException;
import com.kce.kmrl.repository.MaintenanceRepository;
import com.kce.kmrl.service.MaintenanceServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.multipart.MultipartFile;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.ExpectedCount.manyTimes;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class MaintenanceServiceImplTest {

    private MaintenanceRepository repository;
    private MongoTemplate mongoTemplate;
    private MockRestServiceServer mockServer;
    private MaintenanceServiceImpl service;

    @TempDir
    Path cofUploadDir;

    @BeforeEach
    void setUp() {
        repository = Mockito.mock(MaintenanceRepository.class);
        mongoTemplate = Mockito.mock(MongoTemplate.class);
        RestClient.Builder restClientBuilder = RestClient.builder();
        mockServer = MockRestServiceServer.bindTo(restClientBuilder).ignoreExpectOrder(true).build();
        service = new MaintenanceServiceImpl(repository, restClientBuilder, cofUploadDir.toString(), "test-gateway-secret", mongoTemplate);
    }

    private void stubFleetVerifyOk(String trainNumber) {
        mockServer.expect(manyTimes(), requestTo("http://fleet-service/api/v1/fleet/" + trainNumber))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess());
    }

    private MultipartFile validCofDocument() {
        return new MockMultipartFile(
                "document", "cof.pdf", "application/pdf",
                "%PDF-1.4\n1 0 obj\n<<>>\nendobj\n".getBytes());
    }

    private MultipartFile emptyDocument() {
        return new MockMultipartFile(
                "document", "empty.pdf", "application/pdf", new byte[0]);
    }

    @Nested
    class RoutineCheckCreation {

        @Test
        void createsScheduledTicket_withFutureDate() {
            stubFleetVerifyOk("KMRL-101");
            CreateTicketRequest req = new CreateTicketRequest();
            req.setTrainNumber("KMRL-101");
            req.setDescription("Routine brake inspection");
            req.setRepairType(RepairType.ROUTINE_CHECK);
            req.setPlannedMaintenanceDate(LocalDate.now().plusDays(3));
            req.setCreatedBy("mds-user");

            when(repository.findByTrainNumber("KMRL-101")).thenReturn(List.of());
            Maintenance saved = new Maintenance();
            saved.setId("rc-001");
            saved.setTrainNumber("KMRL-101");
            saved.setRepairType(RepairType.ROUTINE_CHECK);
            saved.setStatus(MaintenanceStatus.SCHEDULED);
            saved.setPlannedMaintenanceDate(req.getPlannedMaintenanceDate());
            saved.setTrainPulled(false);
            saved.setWithdrawalStatus(TrainWithdrawalStatus.NOT_REQUIRED);
            when(repository.save(any())).thenReturn(saved);

            MaintenanceResponse res = service.createTicket(req);

            assertEquals(MaintenanceStatus.SCHEDULED, res.getStatus());
            assertEquals(RepairType.ROUTINE_CHECK, res.getRepairType());
            assertFalse(res.isTrainPulled());
            assertEquals(TrainWithdrawalStatus.NOT_REQUIRED, res.getWithdrawalStatus());
        }

        @Test
        void defaultsRoutineCheckPlannedDateToTomorrow_whenOmitted() {
            stubFleetVerifyOk("KMRL-102");
            CreateTicketRequest req = new CreateTicketRequest();
            req.setTrainNumber("KMRL-102");
            req.setDescription("Routine check without explicit date");
            req.setRepairType(RepairType.ROUTINE_CHECK);
            req.setPlannedMaintenanceDate(null);
            req.setCreatedBy("mds-user");

            when(repository.findByTrainNumber("KMRL-102")).thenReturn(List.of());
            when(repository.save(any())).thenAnswer(inv -> {
                Maintenance m = inv.getArgument(0);
                m.setId("rc-002");
                return m;
            });

            MaintenanceResponse res = service.createTicket(req);

            assertEquals(LocalDate.now().plusDays(1), res.getPlannedMaintenanceDate());
            assertEquals(MaintenanceStatus.SCHEDULED, res.getStatus());
            assertEquals(RepairType.ROUTINE_CHECK, res.getRepairType());
            assertFalse(res.isTrainPulled());
            assertEquals(TrainWithdrawalStatus.NOT_REQUIRED, res.getWithdrawalStatus());
        }

        @Test
        void rejectsRoutineCheck_withTodayDate() {
            stubFleetVerifyOk("KMRL-103B");
            CreateTicketRequest req = new CreateTicketRequest();
            req.setTrainNumber("KMRL-103B");
            req.setDescription("Today is not strictly future");
            req.setRepairType(RepairType.ROUTINE_CHECK);
            req.setPlannedMaintenanceDate(LocalDate.now());
            req.setCreatedBy("mds-user");

            when(repository.findByTrainNumber("KMRL-103B")).thenReturn(List.of());

            assertThrows(InvalidRequestException.class, () -> service.createTicket(req));
        }

        @Test
        void rejectsRoutineCheck_withPastDate() {
            stubFleetVerifyOk("KMRL-103");
            CreateTicketRequest req = new CreateTicketRequest();
            req.setTrainNumber("KMRL-103");
            req.setDescription("Past date");
            req.setRepairType(RepairType.ROUTINE_CHECK);
            req.setPlannedMaintenanceDate(LocalDate.now().minusDays(1));
            req.setCreatedBy("mds-user");

            when(repository.findByTrainNumber("KMRL-103")).thenReturn(List.of());

            assertThrows(InvalidRequestException.class, () -> service.createTicket(req));
        }

        @Test
        void rejectsOtherRepairType_withPlannedDate() {
            stubFleetVerifyOk("KMRL-104");
            CreateTicketRequest req = new CreateTicketRequest();
            req.setTrainNumber("KMRL-104");
            req.setDescription("Corrective with date");
            req.setRepairType(RepairType.CORRECTIVE);
            req.setPlannedMaintenanceDate(LocalDate.now().plusDays(2));
            req.setCreatedBy("mds-user");

            when(repository.findByTrainNumber("KMRL-104")).thenReturn(List.of());

            assertThrows(InvalidRequestException.class, () -> service.createTicket(req));
        }
    }

    @Nested
    class ImmediateWithdrawalCreation {

        @Test
        void rejectsCreation_whenUnresolvedTicketExists() {
            Maintenance existing = buildTicket("existing", "KMRL-200", MaintenanceStatus.IN_PROGRESS);
            when(repository.findByTrainNumber("KMRL-200")).thenReturn(List.of(existing));

            CreateTicketRequest req = new CreateTicketRequest();
            req.setTrainNumber("KMRL-200");
            req.setDescription("Duplicate");
            req.setRepairType(RepairType.CORRECTIVE);
            req.setCreatedBy("sada-user");

            assertThrows(InvalidRequestException.class, () -> service.createTicket(req));
        }

        @Test
        void rejectsCreation_whenScheduledRoutineCheckExists() {
            Maintenance existing = buildTicketWithRepairType(
                    "rc-existing", "KMRL-201", MaintenanceStatus.SCHEDULED, RepairType.ROUTINE_CHECK);
            existing.setTrainPulled(false);
            when(repository.findByTrainNumber("KMRL-201")).thenReturn(List.of(existing));

            CreateTicketRequest req = new CreateTicketRequest();
            req.setTrainNumber("KMRL-201");
            req.setDescription("Another ticket while SCHEDULED exists");
            req.setRepairType(RepairType.CORRECTIVE);
            req.setCreatedBy("sada-user");

            assertThrows(InvalidRequestException.class, () -> service.createTicket(req));
        }
    }

    @Nested
    class BeginRoutineMaintenance {

        @Test
        void rejects_whenTicketNotScheduled() {
            Maintenance ticket = buildTicketWithRepairType(
                    "rc-ip", "KMRL-300", MaintenanceStatus.IN_PROGRESS, RepairType.ROUTINE_CHECK);
            when(repository.findById("rc-ip")).thenReturn(Optional.of(ticket));

            assertThrows(InvalidRequestException.class,
                    () -> service.beginRoutineMaintenance("rc-ip"));
        }

        @Test
        void rejects_whenRepairTypeNotRoutineCheck() {
            Maintenance ticket = buildTicketWithRepairType(
                    "wrong-type", "KMRL-301", MaintenanceStatus.SCHEDULED, RepairType.CORRECTIVE);
            when(repository.findById("wrong-type")).thenReturn(Optional.of(ticket));

            assertThrows(InvalidRequestException.class,
                    () -> service.beginRoutineMaintenance("wrong-type"));
        }

        @Test
        void rejects_whenCalledBeforePlannedDate() {
            Maintenance ticket = buildTicketWithRepairType(
                    "future", "KMRL-302", MaintenanceStatus.SCHEDULED, RepairType.ROUTINE_CHECK);
            ticket.setPlannedMaintenanceDate(LocalDate.now().plusDays(5));
            when(repository.findById("future")).thenReturn(Optional.of(ticket));

            assertThrows(InvalidRequestException.class,
                    () -> service.beginRoutineMaintenance("future"));
        }
    }

    @Nested
    class ApproverDecision {

        @Test
        void acceptsCompleted_fromPendingClosure() {
            mockServer.expect(manyTimes(), requestTo("http://fleet-service/api/v1/fleet/KMRL-400/status"))
                    .andExpect(method(HttpMethod.PUT))
                    .andRespond(withSuccess());
            Maintenance ticket = buildTicket("ad-001", "KMRL-400", MaintenanceStatus.PENDING_CLOSURE);
            when(repository.findById("ad-001")).thenReturn(Optional.of(ticket));
            when(repository.save(any())).thenAnswer(i -> i.getArgument(0));

            MaintenanceResponse res = service.applyApproverDecision("ad-001", "COMPLETED", "Looks good");
            assertEquals(MaintenanceStatus.COMPLETED, res.getStatus());
        }

        @Test
        void acceptsInProgress_fromPendingClosure() {
            Maintenance ticket = buildTicket("ad-002", "KMRL-401", MaintenanceStatus.PENDING_CLOSURE);
            when(repository.findById("ad-002")).thenReturn(Optional.of(ticket));
            when(repository.save(any())).thenAnswer(i -> i.getArgument(0));

            MaintenanceResponse res = service.applyApproverDecision("ad-002", "IN_PROGRESS", "Redo the work");
            assertEquals(MaintenanceStatus.IN_PROGRESS, res.getStatus());
        }

        @Test
        void rejects_invalidDecisionStatus() {
            Maintenance ticket = buildTicket("ad-003", "KMRL-402", MaintenanceStatus.PENDING_CLOSURE);
            when(repository.findById("ad-003")).thenReturn(Optional.of(ticket));

            assertThrows(InvalidRequestException.class,
                    () -> service.applyApproverDecision("ad-003", "CANCELLED", null));
        }

        @Test
        void throwsTicketNotFound() {
            when(repository.findById("ghost")).thenReturn(Optional.empty());
            assertThrows(TicketNotFoundException.class,
                    () -> service.applyApproverDecision("ghost", "COMPLETED", null));
        }
    }

    @Nested
    class CertificateOfFitness {

        @Test
        void rejectsCoF_whenTicketNotInProgress() {
            Maintenance ticket = buildTicket("cof-bad-state", "KMRL-500", MaintenanceStatus.PENDING_CLOSURE);
            when(repository.findById("cof-bad-state")).thenReturn(Optional.of(ticket));

            assertThrows(InvalidRequestException.class,
                    () -> service.submitCertificateOfFitness("cof-bad-state",
                            cofRequest("Eng"), validCofDocument()));
        }

        @Test
        void rejectsCoF_whenDocumentMissing() {
            Maintenance ticket = buildTicket("cof-nodoc", "KMRL-501", MaintenanceStatus.IN_PROGRESS);
            when(repository.findById("cof-nodoc")).thenReturn(Optional.of(ticket));

            assertThrows(InvalidRequestException.class,
                    () -> service.submitCertificateOfFitness("cof-nodoc", cofRequest("Eng"), null));
        }

        @Test
        void rejectsCoF_whenDocumentEmpty() {
            Maintenance ticket = buildTicket("cof-empty", "KMRL-502", MaintenanceStatus.IN_PROGRESS);
            when(repository.findById("cof-empty")).thenReturn(Optional.of(ticket));

            assertThrows(InvalidRequestException.class,
                    () -> service.submitCertificateOfFitness("cof-empty", cofRequest("Eng"), emptyDocument()));
        }

        @Test
        void acceptsCoF_withValidDocument() {
            mockServer.expect(manyTimes(), requestTo("http://approver-service/api/approver/tasks/pending"))
                    .andExpect(method(HttpMethod.GET))
                    .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
            mockServer.expect(manyTimes(), requestTo("http://approver-service/api/approver/tasks/submit"))
                    .andExpect(method(HttpMethod.POST))
                    .andRespond(withSuccess());
            Maintenance ticket = buildTicket("cof-ok", "KMRL-503", MaintenanceStatus.IN_PROGRESS);
            when(repository.findById("cof-ok")).thenReturn(Optional.of(ticket));
            when(mongoTemplate.findAndModify(any(Query.class), any(Update.class),
                    any(FindAndModifyOptions.class), Mockito.eq(Maintenance.class)))
                    .thenAnswer(inv -> {
                        ticket.setStatus(MaintenanceStatus.PENDING_CLOSURE);
                        return ticket;
                    });
            when(repository.save(any())).thenAnswer(i -> i.getArgument(0));

            MaintenanceResponse res = service.submitCertificateOfFitness(
                    "cof-ok", cofRequest("Engineer A"), validCofDocument());

            assertEquals(MaintenanceStatus.PENDING_CLOSURE, res.getStatus());
        }

        private CertificateOfFitnessRequest cofRequest(String name) {
            CertificateOfFitnessRequest r = new CertificateOfFitnessRequest();
            r.setEngineerName(name);
            r.setRemarks("All checks passed");
            return r;
        }
    }

    @Nested
    class RetryApproval {

        @Test
        void retryApproval_throwsWhenNotPendingClosure() {
            Maintenance ticket = buildTicket("id-retry-bad", "KMRL-600", MaintenanceStatus.IN_PROGRESS);
            ticket.setApprovalSubmissionFailed(true);
            when(repository.findById("id-retry-bad")).thenReturn(Optional.of(ticket));

            assertThrows(InvalidRequestException.class,
                    () -> service.retryApprovalSubmission("id-retry-bad"));
        }

        @Test
        void retryApproval_throwsWhenFlagNotSet() {
            Maintenance ticket = buildTicket("id-retry-noflag", "KMRL-601", MaintenanceStatus.PENDING_CLOSURE);
            ticket.setApprovalSubmissionFailed(false);
            when(repository.findById("id-retry-noflag")).thenReturn(Optional.of(ticket));

            assertThrows(InvalidRequestException.class,
                    () -> service.retryApprovalSubmission("id-retry-noflag"));
        }
    }

    @Nested
    class DeletionGuard {

        @Test
        void allowsDeletionOfOpenTicket() {
            Maintenance ticket = buildTicket("del-open", "KMRL-700", MaintenanceStatus.OPEN);
            ticket.setTrainPulled(false);
            when(repository.findById("del-open")).thenReturn(Optional.of(ticket));
            when(repository.findByTrainNumber("KMRL-700")).thenReturn(List.of());

            assertDoesNotThrow(() -> service.deleteTicket("del-open"));
            Mockito.verify(repository).deleteById("del-open");
        }

        @Test
        void allowsDeletionOfScheduledRoutineCheck() {
            Maintenance ticket = buildTicketWithRepairType(
                    "del-sched", "KMRL-701", MaintenanceStatus.SCHEDULED, RepairType.ROUTINE_CHECK);
            ticket.setTrainPulled(false);
            when(repository.findById("del-sched")).thenReturn(Optional.of(ticket));
            when(repository.findByTrainNumber("KMRL-701")).thenReturn(List.of());

            assertDoesNotThrow(() -> service.deleteTicket("del-sched"));
            Mockito.verify(repository).deleteById("del-sched");
        }

        @Test
        void allowsDeletionOfInProgressTicket() {
            mockServer.expect(manyTimes(), requestTo("http://fleet-service/api/v1/fleet/KMRL-702/status"))
                    .andExpect(method(HttpMethod.PUT))
                    .andRespond(withSuccess());
            Maintenance ticket = buildTicket("del-ip", "KMRL-702", MaintenanceStatus.IN_PROGRESS);
            ticket.setTrainPulled(true);
            when(repository.findById("del-ip")).thenReturn(Optional.of(ticket));
            when(repository.findByTrainNumber("KMRL-702")).thenReturn(List.of());

            assertDoesNotThrow(() -> service.deleteTicket("del-ip"));
            Mockito.verify(repository).deleteById("del-ip");
        }

        @Test
        void rejectsDeletionOfPendingClosureTicket() {
            Maintenance ticket = buildTicket("del-pc", "KMRL-703", MaintenanceStatus.PENDING_CLOSURE);
            when(repository.findById("del-pc")).thenReturn(Optional.of(ticket));

            assertThrows(InvalidRequestException.class, () -> service.deleteTicket("del-pc"));
            Mockito.verify(repository, Mockito.never()).deleteById(any());
        }

        @Test
        void rejectsDeletionOfCompletedTicket() {
            Maintenance ticket = buildTicket("del-done", "KMRL-704", MaintenanceStatus.COMPLETED);
            when(repository.findById("del-done")).thenReturn(Optional.of(ticket));

            assertThrows(InvalidRequestException.class, () -> service.deleteTicket("del-done"));
        }

        @Test
        void rejectsDeletionOfCancelledTicket() {
            Maintenance ticket = buildTicket("del-cancel", "KMRL-705", MaintenanceStatus.CANCELLED);
            when(repository.findById("del-cancel")).thenReturn(Optional.of(ticket));

            assertThrows(InvalidRequestException.class, () -> service.deleteTicket("del-cancel"));
        }
    }

    @Test
    void getAllTickets_mapsEntitiesToResponses() {
        Maintenance ticket = new Maintenance();
        ticket.setId("id-all");
        ticket.setTrainNumber("KMRL-205");
        ticket.setRepairType(RepairType.CORRECTIVE);
        when(repository.findAll()).thenReturn(List.of(ticket));

        List<MaintenanceResponse> results = service.getAllTickets();

        assertEquals(1, results.size());
        assertEquals("KMRL-205", results.get(0).getTrainNumber());
    }

    @Test
    void getTicketById_throwsWhenNotFound() {
        when(repository.findById("ghost")).thenReturn(Optional.empty());
        assertThrows(TicketNotFoundException.class, () -> service.getTicketById("ghost"));
    }

    @Test
    void repairTypeFromString_rejectsInvalidValue() {
        assertThrows(InvalidRequestException.class, () -> RepairType.fromString("URGENT-ISH"));
    }

    @Test
    void repairTypeFromString_isCaseInsensitive() {
        assertEquals(RepairType.CORRECTIVE, RepairType.fromString("corrective"));
    }

    @Test
    void routineCheck_doesNotRequireImmediateWithdrawal() {
        assertFalse(RepairType.ROUTINE_CHECK.requiresImmediateWithdrawal());
    }

    @Test
    void otherRepairTypes_requireImmediateWithdrawal() {
        assertTrue(RepairType.CORRECTIVE.requiresImmediateWithdrawal());
        assertTrue(RepairType.EMERGENCY.requiresImmediateWithdrawal());
        assertTrue(RepairType.OVERHAUL.requiresImmediateWithdrawal());
    }

    @Test
    void maintenanceStatusFromString_rejectsInvalidValue() {
        assertThrows(InvalidRequestException.class, () -> MaintenanceStatus.fromString("DONE_ISH"));
    }

    @Test
    void assertValidTransition_allowsValidTransitions() {
        assertDoesNotThrow(() -> MaintenanceStatus.assertValidTransition(
                MaintenanceStatus.OPEN, MaintenanceStatus.IN_PROGRESS));
        assertDoesNotThrow(() -> MaintenanceStatus.assertValidTransition(
                MaintenanceStatus.SCHEDULED, MaintenanceStatus.IN_PROGRESS));
        assertDoesNotThrow(() -> MaintenanceStatus.assertValidTransition(
                MaintenanceStatus.SCHEDULED, MaintenanceStatus.CANCELLED));
        assertDoesNotThrow(() -> MaintenanceStatus.assertValidTransition(
                MaintenanceStatus.IN_PROGRESS, MaintenanceStatus.PENDING_CLOSURE));
        assertDoesNotThrow(() -> MaintenanceStatus.assertValidTransition(
                MaintenanceStatus.IN_PROGRESS, MaintenanceStatus.CANCELLED));
        assertDoesNotThrow(() -> MaintenanceStatus.assertValidTransition(
                MaintenanceStatus.PENDING_CLOSURE, MaintenanceStatus.COMPLETED));
        assertDoesNotThrow(() -> MaintenanceStatus.assertValidTransition(
                MaintenanceStatus.PENDING_CLOSURE, MaintenanceStatus.IN_PROGRESS));
    }

    @Test
    void assertValidTransition_rejectsInvalidTransitions() {
        assertThrows(InvalidRequestException.class, () ->
                MaintenanceStatus.assertValidTransition(MaintenanceStatus.OPEN, MaintenanceStatus.COMPLETED));
        assertThrows(InvalidRequestException.class, () ->
                MaintenanceStatus.assertValidTransition(MaintenanceStatus.COMPLETED, MaintenanceStatus.IN_PROGRESS));
        assertThrows(InvalidRequestException.class, () ->
                MaintenanceStatus.assertValidTransition(MaintenanceStatus.PENDING_CLOSURE, MaintenanceStatus.CANCELLED));
        assertThrows(InvalidRequestException.class, () ->
                MaintenanceStatus.assertValidTransition(MaintenanceStatus.CANCELLED, MaintenanceStatus.OPEN));
        assertThrows(InvalidRequestException.class, () ->
                MaintenanceStatus.assertValidTransition(MaintenanceStatus.SCHEDULED, MaintenanceStatus.COMPLETED));
    }

    @Nested
    class DependencyAndAutoActivation {

        @Test
        void autoActivate_preservesScheduledAndMarksWithdrawalFailed_whenScheduleFails() {
            Maintenance ticket = buildTicketWithRepairType(
                    "auto-fail", "KMRL-801", MaintenanceStatus.SCHEDULED, RepairType.ROUTINE_CHECK);
            ticket.setPlannedMaintenanceDate(LocalDate.now());

            when(repository.findByStatusAndPlannedMaintenanceDateLessThanEqual(
                    eq(MaintenanceStatus.SCHEDULED), any(LocalDate.class)))
                    .thenReturn(List.of(ticket));
            when(mongoTemplate.findAndModify(any(Query.class), any(Update.class),
                    any(FindAndModifyOptions.class), eq(Maintenance.class)))
                    .thenReturn(ticket);
            when(repository.save(any())).thenAnswer(i -> i.getArgument(0));

            mockServer.expect(requestTo("http://schedule-service/api/v1/schedule/trips/withdraw-train"))
                    .andExpect(method(HttpMethod.POST))
                    .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

            service.autoActivateScheduledMaintenance();

            assertEquals(MaintenanceStatus.SCHEDULED, ticket.getStatus());
            assertFalse(ticket.isTrainPulled());
            assertEquals(TrainWithdrawalStatus.WITHDRAWAL_FAILED, ticket.getWithdrawalStatus());
            assertNull(ticket.getTrainPulledAt());
            mockServer.verify();
        }

        @Test
        void autoActivate_transitionsToInProgressAndUpdatesFleet_whenScheduleSucceeds() {
            Maintenance ticket = buildTicketWithRepairType(
                    "auto-ok", "KMRL-802", MaintenanceStatus.SCHEDULED, RepairType.ROUTINE_CHECK);
            ticket.setPlannedMaintenanceDate(LocalDate.now());

            when(repository.findByStatusAndPlannedMaintenanceDateLessThanEqual(
                    eq(MaintenanceStatus.SCHEDULED), any(LocalDate.class)))
                    .thenReturn(List.of(ticket));
            when(mongoTemplate.findAndModify(any(Query.class), any(Update.class),
                    any(FindAndModifyOptions.class), eq(Maintenance.class)))
                    .thenReturn(ticket);
            when(repository.save(any())).thenAnswer(i -> i.getArgument(0));

            mockServer.expect(requestTo("http://schedule-service/api/v1/schedule/trips/withdraw-train"))
                    .andExpect(method(HttpMethod.POST))
                    .andRespond(withSuccess());
            mockServer.expect(requestTo("http://fleet-service/api/v1/fleet/KMRL-802/status"))
                    .andExpect(method(HttpMethod.PUT))
                    .andRespond(withSuccess());

            service.autoActivateScheduledMaintenance();

            assertEquals(MaintenanceStatus.IN_PROGRESS, ticket.getStatus());
            assertTrue(ticket.isTrainPulled());
            assertEquals(TrainWithdrawalStatus.PULLED, ticket.getWithdrawalStatus());
            assertNotNull(ticket.getTrainPulledAt());
            assertFalse(ticket.isFleetStatusSyncFailed());
            mockServer.verify();
        }

        @Test
        void autoActivate_skipsTicketAlreadyClaimedByAnotherInstance() {
            Maintenance ticket = buildTicketWithRepairType(
                    "auto-dup", "KMRL-803", MaintenanceStatus.SCHEDULED, RepairType.ROUTINE_CHECK);
            ticket.setPlannedMaintenanceDate(LocalDate.now());

            when(repository.findByStatusAndPlannedMaintenanceDateLessThanEqual(
                    eq(MaintenanceStatus.SCHEDULED), any(LocalDate.class)))
                    .thenReturn(List.of(ticket));
            // Second instance fails atomic claim (returns null)
            when(mongoTemplate.findAndModify(any(Query.class), any(Update.class),
                    any(FindAndModifyOptions.class), eq(Maintenance.class)))
                    .thenReturn(null);

            service.autoActivateScheduledMaintenance();

            assertEquals(MaintenanceStatus.SCHEDULED, ticket.getStatus());
            verify(repository, never()).save(any());
            mockServer.verify();
        }

        @Test
        void verifyTrain_throwsServiceUnavailable_whenFleetServiceDown() {
            CreateTicketRequest req = new CreateTicketRequest();
            req.setTrainNumber("KMRL-804");
            req.setDescription("Fleet unreachable");
            req.setRepairType(RepairType.ROUTINE_CHECK);
            req.setPlannedMaintenanceDate(LocalDate.now().plusDays(1));
            req.setCreatedBy("mds-user");

            when(repository.findByTrainNumber("KMRL-804")).thenReturn(List.of());
            mockServer.expect(requestTo("http://fleet-service/api/v1/fleet/KMRL-804"))
                    .andExpect(method(HttpMethod.GET))
                    .andRespond(req1 -> { throw new ResourceAccessException("Connection refused"); });

            assertThrows(DependentServiceUnavailableException.class, () -> service.createTicket(req));
            verify(repository, never()).save(any());
        }

        @Test
        void verifyTrain_throwsInvalidRequest_whenFleetReturns404() {
            CreateTicketRequest req = new CreateTicketRequest();
            req.setTrainNumber("KMRL-404");
            req.setDescription("Unknown train");
            req.setRepairType(RepairType.ROUTINE_CHECK);
            req.setPlannedMaintenanceDate(LocalDate.now().plusDays(1));
            req.setCreatedBy("mds-user");

            when(repository.findByTrainNumber("KMRL-404")).thenReturn(List.of());
            mockServer.expect(requestTo("http://fleet-service/api/v1/fleet/KMRL-404"))
                    .andExpect(method(HttpMethod.GET))
                    .andRespond(withStatus(HttpStatus.NOT_FOUND));

            assertThrows(InvalidRequestException.class, () -> service.createTicket(req));
            verify(repository, never()).save(any());
        }

        @Test
        void fleetStatusSyncFailure_isMarkedVisibleAndRecoverableWithoutReWithdrawing() {
            Maintenance ticket = buildTicket("sync-1", "KMRL-805", MaintenanceStatus.PENDING_CLOSURE);
            when(repository.findById("sync-1")).thenReturn(Optional.of(ticket));
            when(repository.save(any())).thenAnswer(i -> i.getArgument(0));

            // 1. Fleet PUT fails during approval completion
            mockServer.expect(requestTo("http://fleet-service/api/v1/fleet/KMRL-805/status"))
                    .andExpect(method(HttpMethod.PUT))
                    .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

            MaintenanceResponse res = service.applyApproverDecision("sync-1", "COMPLETED", "Approved");
            assertEquals(MaintenanceStatus.COMPLETED, res.getStatus());
            assertTrue(res.isFleetStatusSyncFailed());
            assertEquals("STANDBY", res.getPendingFleetStatus());

            // 2. Retry succeeds without calling schedule withdrawal
            mockServer.verify();
            mockServer.reset();
            when(repository.findByFleetStatusSyncFailedTrue()).thenReturn(List.of(ticket));
            mockServer.expect(requestTo("http://fleet-service/api/v1/fleet/KMRL-805/status"))
                    .andExpect(method(HttpMethod.PUT))
                    .andRespond(withSuccess());

            service.retryPendingFleetStatusSync();

            assertFalse(ticket.isFleetStatusSyncFailed());
            assertNull(ticket.getPendingFleetStatus());
            mockServer.verify();
        }

        @Test
        void beginRoutineMaintenance_recordsWithdrawalFailedAndAllowsRetry_whenScheduleFails() {
            Maintenance ticket = buildTicketWithRepairType(
                    "rc-man-1", "KMRL-806", MaintenanceStatus.SCHEDULED, RepairType.ROUTINE_CHECK);
            ticket.setPlannedMaintenanceDate(LocalDate.now());
            when(repository.findById("rc-man-1")).thenReturn(Optional.of(ticket));
            when(repository.save(any())).thenAnswer(i -> i.getArgument(0));

            mockServer.expect(requestTo("http://schedule-service/api/v1/schedule/trips/withdraw-train"))
                    .andExpect(method(HttpMethod.POST))
                    .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

            assertThrows(WithdrawalFailedException.class, () -> service.beginRoutineMaintenance("rc-man-1"));
            assertEquals(MaintenanceStatus.SCHEDULED, ticket.getStatus());
            assertFalse(ticket.isTrainPulled());
            assertEquals(TrainWithdrawalStatus.WITHDRAWAL_FAILED, ticket.getWithdrawalStatus());

            // Retry withdrawal now succeeds
            mockServer.verify();
            mockServer.reset();
            mockServer.expect(requestTo("http://schedule-service/api/v1/schedule/trips/withdraw-train"))
                    .andExpect(method(HttpMethod.POST))
                    .andRespond(withSuccess());
            mockServer.expect(requestTo("http://fleet-service/api/v1/fleet/KMRL-806/status"))
                    .andExpect(method(HttpMethod.PUT))
                    .andRespond(withSuccess());

            MaintenanceResponse retried = service.retryWithdrawal("rc-man-1");
            assertEquals(MaintenanceStatus.IN_PROGRESS, retried.getStatus());
            assertTrue(retried.isTrainPulled());
            assertEquals(TrainWithdrawalStatus.PULLED, retried.getWithdrawalStatus());
            mockServer.verify();
        }

        @Test
        void deleteTicket_preservesCancelledAuditAndThrows503_whenFleetRestoreFails() {
            Maintenance ticket = buildTicket("del-fail", "KMRL-807", MaintenanceStatus.IN_PROGRESS);
            ticket.setTrainPulled(true);
            when(repository.findById("del-fail")).thenReturn(Optional.of(ticket));
            when(repository.findByTrainNumber("KMRL-807")).thenReturn(List.of(ticket));
            when(repository.save(any())).thenAnswer(i -> i.getArgument(0));

            mockServer.expect(requestTo("http://fleet-service/api/v1/fleet/KMRL-807/status"))
                    .andExpect(method(HttpMethod.PUT))
                    .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

            assertThrows(DependentServiceUnavailableException.class, () -> service.deleteTicket("del-fail"));
            verify(repository, never()).deleteById("del-fail");
            assertEquals(MaintenanceStatus.CANCELLED, ticket.getStatus());
            assertTrue(ticket.isFleetStatusSyncFailed());
            assertEquals("STANDBY", ticket.getPendingFleetStatus());
            mockServer.verify();
        }

        @Test
        void createTicket_rejectsConcurrentDuplicateCreation_viaAtomicTrainLock() {
            stubFleetVerifyOk("KMRL-808");
            doThrow(new DuplicateKeyException("duplicate trainNumber"))
                    .when(mongoTemplate).insert(any(Map.class), eq("maintenance_train_locks"));

            CreateTicketRequest req = new CreateTicketRequest();
            req.setTrainNumber("KMRL-808");
            req.setDescription("Concurrent ticket");
            req.setRepairType(RepairType.ROUTINE_CHECK);
            req.setPlannedMaintenanceDate(LocalDate.now().plusDays(1));
            req.setCreatedBy("mds-user");

            assertThrows(InvalidRequestException.class, () -> service.createTicket(req));
            verify(repository, never()).save(any());
        }

        @Test
        void retryApprovalSubmission_skipsDuplicatePost_whenPendingTaskAlreadyExistsOnApprover() {
            Maintenance ticket = buildTicket("idemp-1", "KMRL-809", MaintenanceStatus.PENDING_CLOSURE);
            ticket.setApprovalSubmissionFailed(true);
            ticket.setApprovalIdempotencyKey("CERTIFICATE_OF_FITNESS:idemp-1");
            ticket.setCofSubmittedBy("Eng");
            when(repository.findById("idemp-1")).thenReturn(Optional.of(ticket));
            when(repository.save(any())).thenAnswer(i -> i.getArgument(0));

            // Approver already has the task from an earlier call whose response was lost
            mockServer.expect(requestTo("http://approver-service/api/approver/tasks/pending"))
                    .andExpect(method(HttpMethod.GET))
                    .andRespond(withSuccess(
                            "[{\"targetEntityId\":\"idemp-1\",\"requestType\":\"CERTIFICATE_OF_FITNESS\"}]",
                            MediaType.APPLICATION_JSON));

            MaintenanceResponse res = service.retryApprovalSubmission("idemp-1");
            assertFalse(res.isApprovalSubmissionFailed());
            assertTrue(res.isApprovalSubmitted());
            mockServer.verify();
        }

        @Test
        void markTrainPulled_throwsTicketNotFound_whenMissing() {
            when(repository.findById("missing-id")).thenReturn(Optional.empty());
            assertThrows(TicketNotFoundException.class,
                    () -> service.markTrainPulled("missing-id", "KMRL-810"));
        }

        @Test
        void submitCoF_rejectsSpoofedPdfContent() {
            Maintenance ticket = buildTicket("cof-spoof", "KMRL-811", MaintenanceStatus.IN_PROGRESS);
            when(repository.findById("cof-spoof")).thenReturn(Optional.of(ticket));

            MockMultipartFile spoofed = new MockMultipartFile(
                    "document", "fake.pdf", "application/pdf",
                    "not a real pdf binary".getBytes());

            CertificateOfFitnessRequest req = new CertificateOfFitnessRequest();
            req.setEngineerName("Eng");

            assertThrows(InvalidRequestException.class,
                    () -> service.submitCertificateOfFitness("cof-spoof", req, spoofed));
            verify(repository, never()).save(any());
        }
    }

    private Maintenance buildTicket(String id, String trainNumber, MaintenanceStatus status) {
        return buildTicketWithRepairType(id, trainNumber, status, RepairType.CORRECTIVE);
    }

    private Maintenance buildTicketWithRepairType(String id, String trainNumber,
                                                   MaintenanceStatus status, RepairType repairType) {
        Maintenance m = new Maintenance();
        m.setId(id);
        m.setTrainNumber(trainNumber);
        m.setStatus(status);
        m.setRepairType(repairType);
        m.setTrainPulled(status == MaintenanceStatus.IN_PROGRESS
                || status == MaintenanceStatus.PENDING_CLOSURE);
        m.setWithdrawalStatus(repairType == RepairType.ROUTINE_CHECK
                ? TrainWithdrawalStatus.NOT_REQUIRED
                : TrainWithdrawalStatus.PULLED);
        return m;
    }
}
