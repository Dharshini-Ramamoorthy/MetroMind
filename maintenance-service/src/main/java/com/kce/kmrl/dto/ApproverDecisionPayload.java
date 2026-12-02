package com.kce.kmrl.dto;

import jakarta.validation.constraints.NotBlank;

public class ApproverDecisionPayload {

    @NotBlank(message = "status is required")
    private String status;

    private String comments;

    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getComments() { return comments; }
    public void setComments(String comments) { this.comments = comments; }
}
