package com.kce.kmrl.approver.controller;

import com.kce.kmrl.approver.dto.ApprovalDecisionRequest;
import com.kce.kmrl.approver.dto.ApprovalHistoryDTO;
import com.kce.kmrl.approver.dto.ApprovalTaskDTO;
import com.kce.kmrl.approver.dto.ApproverStatsResponse;
import com.kce.kmrl.approver.entity.ApprovalTask;
import com.kce.kmrl.approver.entity.RequestType;
import com.kce.kmrl.approver.dto.ApprovalTaskSubmissionRequest;
import com.kce.kmrl.approver.service.ApproverService;

import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import org.springframework.data.domain.Page;

@RestController
@RequestMapping("/api/approver")
public class ApproverController {

    @Autowired
    private ApproverService approverService;

    @PreAuthorize("hasAnyRole('SYSTEM','SADA','OC','MDS','ADMIN')")
    @PostMapping("/tasks/submit")
    public ResponseEntity<ApprovalTaskDTO> submitTask(
            @Valid @RequestBody ApprovalTaskSubmissionRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {
        ApprovalTask task = new ApprovalTask();
        task.setTargetEntityId(request.getTargetEntityId());
        task.setRequestType(request.getRequestType());
        task.setTitle(request.getTitle());
        task.setDescription(request.getDescription());
        task.setPriority(request.getPriority());
        task.setMetadata(request.getMetadata());
        task.setRequestedBy(authentication != null ? authentication.getName() : "system");
        task.setAssignedApproverRole(request.getRequestType() == RequestType.USER_REGISTRATION ? "ADMIN" : "SADA");
        return ResponseEntity.ok(approverService.createApprovalTask(task, idempotencyKey));
    }

    @PreAuthorize("hasAnyRole('SADA','ADMIN')")
    @GetMapping("/tasks/pending")
    public ResponseEntity<List<ApprovalTaskDTO>> getPendingTasks(Authentication authentication) {
        String approverRole = authentication != null
                ? authentication.getAuthorities().stream().findFirst().map(Object::toString).orElse("")
                : "";
        return ResponseEntity.ok(approverService.getPendingTasks(approverRole));
    }

    @PreAuthorize("hasAnyRole('SADA','ADMIN')")
    @PostMapping("/tasks/{taskId}/decision")
    public ResponseEntity<ApprovalTaskDTO> processDecision(
            @PathVariable String taskId,
            @Valid @RequestBody ApprovalDecisionRequest decision,
            Authentication authentication) {

        String approverUser = authentication != null ? authentication.getName() : "unknown";
        String approverRole = authentication != null
                ? authentication.getAuthorities().stream().findFirst().map(Object::toString).orElse("")
                : "";

        return ResponseEntity.ok(approverService.processDecision(taskId, decision, approverUser, approverRole));
    }

    @PreAuthorize("hasAnyRole('SADA','ADMIN')")
    @PostMapping("/tasks/{taskId}/retry-callback")
    public ResponseEntity<ApprovalTaskDTO> retryCallback(
            @PathVariable String taskId,
            Authentication authentication) {
        String approverRole = authentication != null
                ? authentication.getAuthorities().stream().findFirst().map(Object::toString).orElse("")
                : "";
        return ResponseEntity.ok(approverService.retryCallback(taskId, approverRole));
    }

    @PreAuthorize("hasAnyRole('SADA','ADMIN')")
    @GetMapping("/stats")
    public ResponseEntity<ApproverStatsResponse> getStats(Authentication authentication) {
        String approverRole = authentication != null
                ? authentication.getAuthorities().stream().findFirst().map(Object::toString).orElse("")
                : "";
        return ResponseEntity.ok(approverService.getApproverStats(approverRole));
    }

    @PreAuthorize("hasAnyRole('SADA','ADMIN','MDS','OC','SYSTEM')")
    @GetMapping("/history")
    public ResponseEntity<List<ApprovalHistoryDTO>> getHistory(Authentication authentication) {
        String approverUser = authentication != null ? authentication.getName() : "unknown";
        String approverRole = authentication != null
                ? authentication.getAuthorities().stream().findFirst().map(Object::toString).orElse("")
                : "";
        return ResponseEntity.ok(approverService.getApprovalHistory(approverRole, approverUser));
    }

    @PreAuthorize("hasAnyRole('SADA','ADMIN','MDS','OC','SYSTEM')")
    @GetMapping("/history/page")
    public ResponseEntity<Page<ApprovalHistoryDTO>> getHistoryPage(
            Authentication authentication,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        String approverUser = authentication != null ? authentication.getName() : "unknown";
        String approverRole = authentication != null
                ? authentication.getAuthorities().stream().findFirst().map(Object::toString).orElse("")
                : "";
        return ResponseEntity.ok(approverService.getApprovalHistory(approverRole, approverUser, page, size));
    }
}