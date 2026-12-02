package com.kce.kmrl.approver.entity;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;
import java.time.LocalDateTime;
import java.util.Map;

@Document(collection = "approval_tasks")
public class ApprovalTask {

    @Id
    private String id;

    private String targetEntityId;
    private RequestType requestType;
    private String title;
    private String description;
    private String priority;
    private ApprovalStatus status = ApprovalStatus.PENDING;
    private CallbackStatus callbackStatus = CallbackStatus.PENDING;
    private String callbackError;
    private LocalDateTime callbackAttemptedAt;
    private String requestedBy;
    private String assignedApproverRole;

    @Indexed(unique = true, sparse = true)
    private String idempotencyKey;

    private Map<String, Object> metadata;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getTargetEntityId() { return targetEntityId; }
    public void setTargetEntityId(String targetEntityId) { this.targetEntityId = targetEntityId; }

    public RequestType getRequestType() { return requestType; }
    public void setRequestType(RequestType requestType) { this.requestType = requestType; }

    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public String getPriority() { return priority; }
    public void setPriority(String priority) { this.priority = priority; }

    public ApprovalStatus getStatus() { return status; }
    public void setStatus(ApprovalStatus status) { this.status = status; }

    public CallbackStatus getCallbackStatus() { return callbackStatus; }
    public void setCallbackStatus(CallbackStatus callbackStatus) { this.callbackStatus = callbackStatus; }

    public String getCallbackError() { return callbackError; }
    public void setCallbackError(String callbackError) { this.callbackError = callbackError; }

    public LocalDateTime getCallbackAttemptedAt() { return callbackAttemptedAt; }
    public void setCallbackAttemptedAt(LocalDateTime callbackAttemptedAt) { this.callbackAttemptedAt = callbackAttemptedAt; }

    public String getRequestedBy() { return requestedBy; }
    public void setRequestedBy(String requestedBy) { this.requestedBy = requestedBy; }

    public String getAssignedApproverRole() { return assignedApproverRole; }
    public void setAssignedApproverRole(String assignedApproverRole) { this.assignedApproverRole = assignedApproverRole; }

    public String getIdempotencyKey() { return idempotencyKey; }
    public void setIdempotencyKey(String idempotencyKey) { this.idempotencyKey = idempotencyKey; }

    public Map<String, Object> getMetadata() { return metadata; }
    public void setMetadata(Map<String, Object> metadata) { this.metadata = metadata; }

    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }

    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
