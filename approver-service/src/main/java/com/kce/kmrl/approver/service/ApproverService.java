package com.kce.kmrl.approver.service;

import com.kce.kmrl.approver.dto.ApprovalDecisionRequest;
import com.kce.kmrl.approver.dto.ApprovalHistoryDTO;
import com.kce.kmrl.approver.dto.ApprovalTaskDTO;
import com.kce.kmrl.approver.dto.ApproverStatsResponse;
import com.kce.kmrl.approver.entity.ApprovalTask;

import java.util.List;
import org.springframework.data.domain.Page;

public interface ApproverService {
    default ApprovalTaskDTO createApprovalTask(ApprovalTask task) {
        return createApprovalTask(task, null);
    }
    ApprovalTaskDTO createApprovalTask(ApprovalTask task, String idempotencyKey);
    List<ApprovalTaskDTO> getPendingTasks(String approverRole);
    ApprovalTaskDTO processDecision(String taskId, ApprovalDecisionRequest decision, String approverUser, String approverRole);
    ApprovalTaskDTO retryCallback(String taskId, String approverRole);
    ApproverStatsResponse getApproverStats(String approverRole);
    List<ApprovalHistoryDTO> getApprovalHistory(String approverRole, String approverUser);
    Page<ApprovalHistoryDTO> getApprovalHistory(String approverRole, String approverUser, int page, int size);
}
