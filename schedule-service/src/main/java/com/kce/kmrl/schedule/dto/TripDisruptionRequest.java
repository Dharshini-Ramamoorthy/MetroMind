package com.kce.kmrl.schedule.dto;

public class TripDisruptionRequest {
    private String reason;
    private String severity;
    private String lastKnownStation;
    private Integer estimatedAffectedPassengers;
    private String operationalNotes;
    public String getReason() { return reason; }
    public void setReason(String value) { this.reason = value; }
    public String getSeverity() { return severity; }
    public void setSeverity(String value) { this.severity = value; }
    public String getLastKnownStation() { return lastKnownStation; }
    public void setLastKnownStation(String value) { this.lastKnownStation = value; }
    public Integer getEstimatedAffectedPassengers() { return estimatedAffectedPassengers; }
    public void setEstimatedAffectedPassengers(Integer value) { this.estimatedAffectedPassengers = value; }
    public String getOperationalNotes() { return operationalNotes; }
    public void setOperationalNotes(String value) { this.operationalNotes = value; }
}
