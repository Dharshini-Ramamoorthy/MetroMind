package com.kce.kmrl.alert.integration.dto;

public class CreateMaintenanceTicketRequest {
    private String trainNumber;
    private String description;
    private String repairType;
    private String createdBy;

    public CreateMaintenanceTicketRequest() {}

    public CreateMaintenanceTicketRequest(String trainNumber, String description, String repairType, String createdBy) {
        this.trainNumber = trainNumber;
        this.description = description;
        this.repairType = repairType;
        this.createdBy = createdBy;
    }

    public String getTrainNumber() { return trainNumber; }
    public void setTrainNumber(String trainNumber) { this.trainNumber = trainNumber; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public String getRepairType() { return repairType; }
    public void setRepairType(String repairType) { this.repairType = repairType; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
}
