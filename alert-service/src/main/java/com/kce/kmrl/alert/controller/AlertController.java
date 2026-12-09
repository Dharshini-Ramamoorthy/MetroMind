package com.kce.kmrl.alert.controller;
import com.kce.kmrl.alert.dto.*;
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
 private final AlertService service;
 public AlertController(AlertService service){this.service=service;}
 @GetMapping public ResponseEntity<List<AlertResponse>> getAll(Authentication a){return ResponseEntity.ok(service.getNotifications(role(a),user(a)));}
 @GetMapping("/summary") public ResponseEntity<AlertSummaryResponse> summary(Authentication a){return ResponseEntity.ok(service.getSummary(role(a),user(a)));}
 @PreAuthorize("hasRole('SYSTEM')") @PostMapping("/events") public ResponseEntity<AlertResponse> create(@Valid @RequestBody NotificationEventRequest r){return ResponseEntity.ok(service.createNotification(r));}
 @PostMapping("/{id}/clear") public ResponseEntity<AlertResponse> clear(@PathVariable String id,Authentication a){return ResponseEntity.ok(service.markAsRead(id,role(a),user(a)));}
 @PostMapping("/{id}/read") public ResponseEntity<AlertResponse> read(@PathVariable String id,Authentication a){return ResponseEntity.ok(service.markAsRead(id,role(a),user(a)));}
 private String role(Authentication a){return a==null?null:a.getAuthorities().stream().findFirst().map(x->x.getAuthority().replaceFirst("^ROLE_","")).orElse(null);}
 private String user(Authentication a){return a==null||a.getPrincipal()==null?null:String.valueOf(a.getPrincipal());}
}