package com.kce.kmrl.fleet.controller;

import com.kce.kmrl.fleet.dto.FleetOverrideRequest;
import com.kce.kmrl.fleet.dto.FleetSummaryDto;
import com.kce.kmrl.fleet.dto.StatusUpdateRequest;
import com.kce.kmrl.fleet.dto.TrackGroupDto;
import com.kce.kmrl.fleet.model.TrainAsset;
import com.kce.kmrl.fleet.service.FleetService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/fleet")
public class FleetController {

    private final FleetService service;

    public FleetController(FleetService service) {
        this.service = service;
    }

    @GetMapping("/summary")
    public ResponseEntity<FleetSummaryDto> getSummary() {
        return ResponseEntity.ok(service.getFleetSummary());
    }

    @GetMapping("/yard")
    public ResponseEntity<List<TrackGroupDto>> getYardTracks() {
        return ResponseEntity.ok(service.getYardTrackGroups());
    }

    @GetMapping("/standby")
    public ResponseEntity<List<TrainAsset>> getStandbyTrains() {
        return ResponseEntity.ok(service.getStandbyTrains());
    }

    @GetMapping("/{trainId}")
    public ResponseEntity<TrainAsset> getTrainById(@PathVariable String trainId) {
        return ResponseEntity.ok(service.getTrainById(trainId));
    }

    @GetMapping("/{trainId}/availability")
    public ResponseEntity<Map<String, Object>> checkTrainAvailability(
            @PathVariable String trainId,
            @RequestParam String start,
            @RequestParam String end,
            @org.springframework.web.bind.annotation.RequestParam(value = "excludeTripId", required = false)
            String excludeTripId,
            @RequestParam(value = "serviceDate", required = false) String serviceDate) {
        boolean available = service.isTrainAvailable(trainId, start, end, excludeTripId, serviceDate);
        String reason = available
                ? "Train is operational, cleared by maintenance, and conflict-free for the requested window"
                : "Train is unavailable due to maintenance, conflicting schedule assignment, or unverified dependency status";
        Map<String, Object> response = new HashMap<>();
        response.put("trainId", trainId);
        response.put("available", available);
        response.put("reason", reason);
        return ResponseEntity.ok(response);
    }

    @PreAuthorize("hasAnyRole('MDS','SADA','SYSTEM')")
    @PutMapping("/{trainId}/status")
    public ResponseEntity<TrainAsset> updateTrainStatus(
            @PathVariable String trainId,
            @Valid @RequestBody StatusUpdateRequest request) {
        return ResponseEntity.ok(service.updateTrainStatus(trainId, request.getStatus()));
    }

    @PreAuthorize("hasAnyRole('MDS','SADA','SYSTEM')")
    @PutMapping("/{trainId}/duty")
    public ResponseEntity<TrainAsset> assignTrainDuty(
            @PathVariable String trainId,
            @RequestParam String tripCode,
            @RequestParam String routeName) {
        return ResponseEntity.ok(service.assignTrainDuty(trainId, tripCode, routeName));
    }

    @PreAuthorize("hasAnyRole('OC','MDS','SADA','SYSTEM')")
    @PostMapping("/{trainId}/override")
    public ResponseEntity<Map<String, Object>> requestOverride(
            @PathVariable String trainId,
            @Valid @RequestBody FleetOverrideRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        return ResponseEntity.ok(service.requestOverride(trainId, request, idempotencyKey));
    }
}
