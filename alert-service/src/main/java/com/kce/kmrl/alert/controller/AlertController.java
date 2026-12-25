package com.kce.kmrl.alert.controller;

import com.kce.kmrl.alert.dto.AlertResponse;
import com.kce.kmrl.alert.dto.AlertSummaryResponse;
import com.kce.kmrl.alert.dto.NotificationEventRequest;
import com.kce.kmrl.alert.service.AlertService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/alerts")
public class AlertController {

    private final AlertService alertService;

    public AlertController(AlertService alertService) {
        this.alertService = alertService;
    }

    @GetMapping
    public ResponseEntity<List<AlertResponse>> getNotifications(Authentication authentication) {
        return ResponseEntity.ok(alertService.getNotifications(
                role(authentication), userId(authentication)));
    }

    @GetMapping("/summary")
    public ResponseEntity<AlertSummaryResponse> getSummary(Authentication authentication) {
        return ResponseEntity.ok(alertService.getSummary(
                role(authentication), userId(authentication)));
    }

    @PreAuthorize("hasRole('SYSTEM')")
    @PostMapping("/events")
    public ResponseEntity<AlertResponse> createNotification(
            @Valid @RequestBody NotificationEventRequest request) {
        return ResponseEntity.ok(alertService.createNotification(request));
    }

    @PostMapping("/{id}/clear")
    public ResponseEntity<AlertResponse> markAsRead(
            @PathVariable String id, Authentication authentication) {
        return ResponseEntity.ok(alertService.markAsRead(
                id, role(authentication), userId(authentication)));
    }

    @PostMapping("/{id}/read")
    public ResponseEntity<AlertResponse> markAsReadExplicit(
            @PathVariable String id, Authentication authentication) {
        return ResponseEntity.ok(alertService.markAsRead(
                id, role(authentication), userId(authentication)));
    }

    private String role(Authentication authentication) {
        if (authentication == null || authentication.getAuthorities() == null) {
            return null;
        }
        return authentication.getAuthorities().stream()
                .findFirst()
                .map(authority -> authority.getAuthority().replaceFirst("^ROLE_", ""))
                .orElse(null);
    }

    private String userId(Authentication authentication) {
        if (authentication == null || authentication.getPrincipal() == null) {
            return null;
        }
        return String.valueOf(authentication.getPrincipal());
    }
}