package com.kce.kmrl.fleet.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public class ScheduleTripDto {

    private String id;
    private String tripCode;
    private String status;
    private String assignedTrainId;
    private String serviceDate;
    private String startTime;
    private String endTime;
    private Integer startMinutes;
    private Integer endMinutes;

    public ScheduleTripDto() {
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getTripCode() { return tripCode; }
    public void setTripCode(String tripCode) { this.tripCode = tripCode; }

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getAssignedTrainId() { return assignedTrainId; }
    public void setAssignedTrainId(String assignedTrainId) { this.assignedTrainId = assignedTrainId; }

    public String getServiceDate() { return serviceDate; }
    public void setServiceDate(String serviceDate) { this.serviceDate = serviceDate; }

    public String getStartTime() { return startTime; }
    public void setStartTime(String startTime) { this.startTime = startTime; }

    public String getEndTime() { return endTime; }
    public void setEndTime(String endTime) { this.endTime = endTime; }

    public Integer getStartMinutes() { return startMinutes; }
    public void setStartMinutes(Integer startMinutes) { this.startMinutes = startMinutes; }

    public Integer getEndMinutes() { return endMinutes; }
    public void setEndMinutes(Integer endMinutes) { this.endMinutes = endMinutes; }
}
