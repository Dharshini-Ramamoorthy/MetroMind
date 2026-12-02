package com.kce.kmrl.approver;

import com.kce.kmrl.approver.dto.ApprovalDecisionRequest;
import com.kce.kmrl.approver.dto.ApprovalTaskDTO;
import com.kce.kmrl.approver.entity.ApprovalHistory;
import com.kce.kmrl.approver.entity.ApprovalStatus;
import com.kce.kmrl.approver.entity.ApprovalTask;
import com.kce.kmrl.approver.entity.CallbackStatus;
import com.kce.kmrl.approver.entity.RequestType;
import com.kce.kmrl.approver.repository.ApprovalHistoryRepository;
import com.kce.kmrl.approver.repository.ApprovalTaskRepository;
import com.kce.kmrl.approver.service.ApproverServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class ApproverServiceImplTest {

    private ApprovalTaskRepository taskRepository;
    private ApprovalHistoryRepository historyRepository;
    private MockRestServiceServer mockServer;
    private ApproverServiceImpl service;

    @BeforeEach
    void setUp() {
        taskRepository = mock(ApprovalTaskRepository.class);
        historyRepository = mock(ApprovalHistoryRepository.class);
        RestClient.Builder builder = RestClient.builder();
        mockServer = MockRestServiceServer.bindTo(builder).build();
        service = new ApproverServiceImpl(taskRepository, historyRepository, builder, "test-secret", null);
    }

    @Test
    void createApprovalTask_isIdempotentForSameKeyAndRejectsDifferentTarget() {
        ApprovalTask existing = new ApprovalTask();
        existing.setId("task-1");
        existing.setRequestType(RequestType.CERTIFICATE_OF_FITNESS);
        existing.setTargetEntityId("t-100");
        existing.setStatus(ApprovalStatus.PENDING);
        existing.setIdempotencyKey("COF:t-100");

        when(taskRepository.findByIdempotencyKey("COF:t-100")).thenReturn(Optional.of(existing));

        ApprovalTask same = new ApprovalTask();
        same.setRequestType(RequestType.CERTIFICATE_OF_FITNESS);
        same.setTargetEntityId("t-100");
        ApprovalTaskDTO dto = service.createApprovalTask(same, "COF:t-100");
        assertEquals("task-1", dto.getTaskId());
        verify(taskRepository, never()).save(any());

        ApprovalTask different = new ApprovalTask();
        different.setRequestType(RequestType.CERTIFICATE_OF_FITNESS);
        different.setTargetEntityId("t-999");
        assertThrows(IllegalArgumentException.class,
                () -> service.createApprovalTask(different, "COF:t-100"));
    }

    @Test
    void createApprovalTask_supersedesPendingScheduleWithoutDeletingHistory() {
        ApprovalTask oldPending = new ApprovalTask();
        oldPending.setId("old-1");
        oldPending.setRequestType(RequestType.SCHEDULE_PROPOSAL);
        oldPending.setTargetEntityId("2026-12-05");
        oldPending.setStatus(ApprovalStatus.PENDING);

        when(taskRepository.findByTargetEntityIdAndRequestTypeAndStatus(
                "2026-12-05", RequestType.SCHEDULE_PROPOSAL, ApprovalStatus.PENDING))
                .thenReturn(List.of(oldPending));
        when(taskRepository.save(any(ApprovalTask.class))).thenAnswer(inv -> {
            ApprovalTask t = inv.getArgument(0);
            if (t.getId() == null) t.setId("new-1");
            return t;
        });

        ApprovalTask incoming = new ApprovalTask();
        incoming.setRequestType(RequestType.SCHEDULE_PROPOSAL);
        incoming.setTargetEntityId("2026-12-05");

        ApprovalTaskDTO created = service.createApprovalTask(incoming, null);
        assertEquals("new-1", created.getTaskId());
        assertEquals(ApprovalStatus.CANCELLED, oldPending.getStatus());
        verify(taskRepository, never()).deleteAll(any());
    }

    @Test
    void processDecision_rejectsInvalidDecisionAndUnauthorizedRole() {
        ApprovalTask task = new ApprovalTask();
        task.setId("task-2");
        task.setRequestType(RequestType.SCHEDULE_PROPOSAL);
        task.setTargetEntityId("2026-12-05");
        task.setStatus(ApprovalStatus.PENDING);
        when(taskRepository.findById("task-2")).thenReturn(Optional.of(task));

        ApprovalDecisionRequest pendingReq = new ApprovalDecisionRequest();
        pendingReq.setDecision(ApprovalStatus.PENDING);
        assertThrows(IllegalArgumentException.class,
                () -> service.processDecision("task-2", pendingReq, "u1", "ROLE_SADA"));

        ApprovalDecisionRequest approveReq = new ApprovalDecisionRequest();
        approveReq.setDecision(ApprovalStatus.APPROVED);
        assertThrows(AccessDeniedException.class,
                () -> service.processDecision("task-2", approveReq, "u1", "ROLE_OC"));
    }

    @Test
    void processDecision_recordsCallbackFailureAndRetriesSafely() {
        ApprovalTask task = new ApprovalTask();
        task.setId("task-3");
        task.setRequestType(RequestType.CERTIFICATE_OF_FITNESS);
        task.setTargetEntityId("cof-3");
        task.setStatus(ApprovalStatus.PENDING);

        when(taskRepository.findById("task-3")).thenReturn(Optional.of(task));
        when(taskRepository.save(any(ApprovalTask.class))).thenAnswer(inv -> inv.getArgument(0));
        when(historyRepository.save(any(ApprovalHistory.class))).thenAnswer(inv -> inv.getArgument(0));
        when(historyRepository.findByTaskId("task-3")).thenReturn(List.of());

        mockServer.expect(requestTo("http://maintenance-service/api/v1/maintenance/tickets/cof-3/status"))
                .andExpect(method(HttpMethod.PATCH))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        ApprovalDecisionRequest req = new ApprovalDecisionRequest();
        req.setDecision(ApprovalStatus.APPROVED);
        ApprovalTaskDTO failed = service.processDecision("task-3", req, "sada1", "ROLE_SADA");

        assertEquals(ApprovalStatus.APPROVED, failed.getStatus());
        assertEquals(CallbackStatus.FAILED, failed.getCallbackStatus());
        assertNotNull(failed.getCallbackError());

        mockServer.reset();
        mockServer.expect(requestTo("http://maintenance-service/api/v1/maintenance/tickets/cof-3/status"))
                .andExpect(method(HttpMethod.PATCH))
                .andRespond(withSuccess());

        ApprovalTaskDTO retried = service.retryCallback("task-3", "ROLE_SADA");
        assertEquals(CallbackStatus.SUCCEEDED, retried.getCallbackStatus());
        assertNull(retried.getCallbackError());
    }

    @Test
    void fleetOverride_usesExplicitTargetStatusOnApprovalAndDoesNotMutateOnRejection() {
        ApprovalTask approveTask = new ApprovalTask();
        approveTask.setId("fo-1");
        approveTask.setRequestType(RequestType.FLEET_OVERRIDE);
        approveTask.setTargetEntityId("TS-01");
        approveTask.setStatus(ApprovalStatus.PENDING);
        approveTask.setMetadata(Map.of("originalStatus", "STANDBY", "targetStatus", "IN_SERVICE"));

        when(taskRepository.findById("fo-1")).thenReturn(Optional.of(approveTask));
        when(taskRepository.save(any(ApprovalTask.class))).thenAnswer(inv -> inv.getArgument(0));
        when(historyRepository.save(any(ApprovalHistory.class))).thenAnswer(inv -> inv.getArgument(0));

        mockServer.expect(requestTo("http://fleet-service/api/v1/fleet/TS-01/status"))
                .andExpect(method(HttpMethod.PUT))
                .andExpect(jsonPath("$.status").value("IN_SERVICE"))
                .andRespond(withSuccess());

        ApprovalDecisionRequest approveReq = new ApprovalDecisionRequest();
        approveReq.setDecision(ApprovalStatus.APPROVED);
        ApprovalTaskDTO approved = service.processDecision("fo-1", approveReq, "sada1", "ROLE_SADA");
        assertEquals(CallbackStatus.SUCCEEDED, approved.getCallbackStatus());
        mockServer.verify();

        ApprovalTask rejectTask = new ApprovalTask();
        rejectTask.setId("fo-2");
        rejectTask.setRequestType(RequestType.FLEET_OVERRIDE);
        rejectTask.setTargetEntityId("TS-02");
        rejectTask.setStatus(ApprovalStatus.PENDING);
        rejectTask.setMetadata(Map.of("originalStatus", "IN_SERVICE", "targetStatus", "STANDBY"));
        when(taskRepository.findById("fo-2")).thenReturn(Optional.of(rejectTask));

        ApprovalDecisionRequest rejectReq = new ApprovalDecisionRequest();
        rejectReq.setDecision(ApprovalStatus.REJECTED);
        rejectReq.setComments("Keep in service");
        ApprovalTaskDTO rejected = service.processDecision("fo-2", rejectReq, "sada1", "ROLE_SADA");
        assertEquals(ApprovalStatus.REJECTED, rejected.getStatus());
        assertEquals(CallbackStatus.NOT_REQUIRED, rejected.getCallbackStatus());
    }
}
