package com.kce.kmrl.fleet.dto;

import com.kce.kmrl.fleet.model.TrainStatus;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

public class FleetOverrideRequest {

    @NotBlank(message = "A reason/justification is required to request a fleet override")
    private String reason;

    @NotNull(message = "Target status is required for a fleet override")
    private TrainStatus targetStatus;

    public FleetOverrideRequest() {}

    public FleetOverrideRequest(String reason, TrainStatus targetStatus) {
        this.reason = reason;
        this.targetStatus = targetStatus;
    }

    public String getReason() { return reason; }
    public void setReason(String reason) { this.reason = reason; }

    public TrainStatus getTargetStatus() { return targetStatus; }
    public void setTargetStatus(TrainStatus targetStatus) { this.targetStatus = targetStatus; }
}
