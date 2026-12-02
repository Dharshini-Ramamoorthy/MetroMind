package com.kce.kmrl.schedule.dto;

import java.util.List;

public class DecideTripsRequest {
    private String serviceDate;
    private List<String> approvedTripIds;
    private List<String> rejectedTripIds;
    private String reason;

    public String getServiceDate() { return serviceDate; }
    public void setServiceDate(String serviceDate) { this.serviceDate = serviceDate; }

    public List<String> getApprovedTripIds() { return approvedTripIds; }
    public void setApprovedTripIds(List<String> approvedTripIds) { this.approvedTripIds = approvedTripIds; }

    public List<String> getRejectedTripIds() { return rejectedTripIds; }
    public void setRejectedTripIds(List<String> rejectedTripIds) { this.rejectedTripIds = rejectedTripIds; }

    public String getReason() { return reason; }
    public void setReason(String reason) { this.reason = reason; }
}
