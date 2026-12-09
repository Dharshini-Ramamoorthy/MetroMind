package com.kce.kmrl.entity;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;
import java.time.Instant;
import java.time.LocalDate;

@Document(collection = "maintenance")
public class Maintenance {

    @Id
    private String id;
    private String trainNumber;
    private String description;
    private RepairType repairType;
    private LocalDate plannedMaintenanceDate;
    private MaintenanceStatus status;
    private String createdBy;
    private String approverComments;
    private Instant createdAt;
    private boolean trainPulled = false;
    private TrainWithdrawalStatus withdrawalStatus = TrainWithdrawalStatus.NOT_REQUIRED;
    private Instant trainPulledAt;
    private String cofDocumentStoredFileName;
    private String cofDocumentOriginalFileName;
    private String cofSubmittedBy;
    private String cofSubmittedByUserId;
    private Instant cofSubmittedAt;
    private boolean approvalSubmissionFailed = false;
    private boolean approvalSubmitted = false;
    private String approvalIdempotencyKey;
    private String approvalRequestedByUserId;
    private boolean fleetStatusSyncFailed = false;
    private String pendingFleetStatus;
    private Instant activationClaimedAt;
    private String activationClaimOwner;
    private String creationIdempotencyKey;

    public Maintenance() {}

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getTrainNumber() { return trainNumber; }
    public void setTrainNumber(String trainNumber) { this.trainNumber = trainNumber; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public RepairType getRepairType() { return repairType; }
    public void setRepairType(RepairType repairType) { this.repairType = repairType; }
    public LocalDate getPlannedMaintenanceDate() { return plannedMaintenanceDate; }
    public void setPlannedMaintenanceDate(LocalDate plannedMaintenanceDate) { this.plannedMaintenanceDate = plannedMaintenanceDate; }
    public MaintenanceStatus getStatus() { return status; }
    public void setStatus(MaintenanceStatus status) { this.status = status; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public String getApproverComments() { return approverComments; }
    public void setApproverComments(String approverComments) { this.approverComments = approverComments; }
    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }
    public boolean isTrainPulled() { return trainPulled; }
    public void setTrainPulled(boolean trainPulled) { this.trainPulled = trainPulled; }
    public TrainWithdrawalStatus getWithdrawalStatus() { return withdrawalStatus; }
    public void setWithdrawalStatus(TrainWithdrawalStatus withdrawalStatus) { this.withdrawalStatus = withdrawalStatus; }
    public Instant getTrainPulledAt() { return trainPulledAt; }
    public void setTrainPulledAt(Instant trainPulledAt) { this.trainPulledAt = trainPulledAt; }
    public String getCofDocumentStoredFileName() { return cofDocumentStoredFileName; }
    public void setCofDocumentStoredFileName(String v) { this.cofDocumentStoredFileName = v; }
    public String getCofDocumentOriginalFileName() { return cofDocumentOriginalFileName; }
    public void setCofDocumentOriginalFileName(String v) { this.cofDocumentOriginalFileName = v; }
    public String getCofSubmittedBy() { return cofSubmittedBy; }
    public void setCofSubmittedBy(String cofSubmittedBy) { this.cofSubmittedBy = cofSubmittedBy; }
    public String getCofSubmittedByUserId() { return cofSubmittedByUserId; }
    public void setCofSubmittedByUserId(String value) { this.cofSubmittedByUserId = value; }
    public Instant getCofSubmittedAt() { return cofSubmittedAt; }
    public void setCofSubmittedAt(Instant cofSubmittedAt) { this.cofSubmittedAt = cofSubmittedAt; }
    public boolean isApprovalSubmissionFailed() { return approvalSubmissionFailed; }
    public void setApprovalSubmissionFailed(boolean v) { this.approvalSubmissionFailed = v; }
    public boolean isApprovalSubmitted() { return approvalSubmitted; }
    public void setApprovalSubmitted(boolean approvalSubmitted) { this.approvalSubmitted = approvalSubmitted; }
    public String getApprovalIdempotencyKey() { return approvalIdempotencyKey; }
    public void setApprovalIdempotencyKey(String approvalIdempotencyKey) { this.approvalIdempotencyKey = approvalIdempotencyKey; }
    public String getApprovalRequestedByUserId() { return approvalRequestedByUserId; }
    public void setApprovalRequestedByUserId(String value) { this.approvalRequestedByUserId = value; }
    public boolean isFleetStatusSyncFailed() { return fleetStatusSyncFailed; }
    public void setFleetStatusSyncFailed(boolean fleetStatusSyncFailed) { this.fleetStatusSyncFailed = fleetStatusSyncFailed; }
    public String getPendingFleetStatus() { return pendingFleetStatus; }
    public void setPendingFleetStatus(String pendingFleetStatus) { this.pendingFleetStatus = pendingFleetStatus; }
    public Instant getActivationClaimedAt() { return activationClaimedAt; }
    public void setActivationClaimedAt(Instant activationClaimedAt) { this.activationClaimedAt = activationClaimedAt; }
    public String getActivationClaimOwner() { return activationClaimOwner; }
    public void setActivationClaimOwner(String activationClaimOwner) { this.activationClaimOwner = activationClaimOwner; }
    public String getCreationIdempotencyKey() { return creationIdempotencyKey; }
    public void setCreationIdempotencyKey(String creationIdempotencyKey) { this.creationIdempotencyKey = creationIdempotencyKey; }
}