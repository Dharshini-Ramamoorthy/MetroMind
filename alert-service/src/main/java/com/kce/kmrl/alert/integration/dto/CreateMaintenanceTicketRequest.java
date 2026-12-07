package com.kce.kmrl.alert.integration.dto;

public class CreateMaintenanceTicketRequest {
    private String trainNumber;
    private String description;
    private String repairType;
    private String createdBy;
    private String idempotencyKey;

    public CreateMaintenanceTicketRequest() {}

    public CreateMaintenanceTicketRequest(String trainNumber, String description, String repairType, String createdBy, String idempotencyKey) {
        this.trainNumber = trainNumber;
        this.description = description;
        this.repairType = repairType;
        this.createdBy = createdBy;
        this.idempotencyKey = idempotencyKey;
    }

    public String getTrainNumber() { return trainNumber; }
    public void setTrainNumber(String trainNumber) { this.trainNumber = trainNumber; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public String getRepairType() { return repairType; }
    public void setRepairType(String repairType) { this.repairType = repairType; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public void setIdempotencyKey(String idempotencyKey) { this.idempotencyKey = idempotencyKey; }
}
