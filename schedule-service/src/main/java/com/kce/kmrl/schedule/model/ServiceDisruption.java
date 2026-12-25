package com.kce.kmrl.schedule.model;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;
import java.time.Instant;

@Document(collection = "service_disruptions")
public class ServiceDisruption {
    @Id private String id;
    @Indexed private String tripId;
    private String trainId;
    private String reason;
    private String severity;
    private String lastKnownStation;
    private Integer estimatedAffectedPassengers;
    private String status;
    private String passengerHandlingStatus;
    private String operationalNotes;
    private String reportedBy;
    private Instant reportedAt;
    private String updatedBy;
    private Instant updatedAt;

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getTripId() { return tripId; }
    public void setTripId(String tripId) { this.tripId = tripId; }
    public String getTrainId() { return trainId; }
    public void setTrainId(String trainId) { this.trainId = trainId; }
    public String getReason() { return reason; }
    public void setReason(String reason) { this.reason = reason; }
    public String getSeverity() { return severity; }
    public void setSeverity(String severity) { this.severity = severity; }
    public String getLastKnownStation() { return lastKnownStation; }
    public void setLastKnownStation(String value) { this.lastKnownStation = value; }
    public Integer getEstimatedAffectedPassengers() { return estimatedAffectedPassengers; }
    public void setEstimatedAffectedPassengers(Integer value) { this.estimatedAffectedPassengers = value; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getPassengerHandlingStatus() { return passengerHandlingStatus; }
    public void setPassengerHandlingStatus(String value) { this.passengerHandlingStatus = value; }
    public String getOperationalNotes() { return operationalNotes; }
    public void setOperationalNotes(String value) { this.operationalNotes = value; }
    public String getReportedBy() { return reportedBy; }
    public void setReportedBy(String value) { this.reportedBy = value; }
    public Instant getReportedAt() { return reportedAt; }
    public void setReportedAt(Instant value) { this.reportedAt = value; }
    public String getUpdatedBy() { return updatedBy; }
    public void setUpdatedBy(String value) { this.updatedBy = value; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(Instant value) { this.updatedAt = value; }
}
