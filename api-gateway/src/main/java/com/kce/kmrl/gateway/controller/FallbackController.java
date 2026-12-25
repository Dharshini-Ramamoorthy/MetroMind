package com.kce.kmrl.gateway.controller;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/fallback")
public class FallbackController {

    @RequestMapping(value = "/user-service", method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE})
    public ResponseEntity<Map<String, Object>> userServiceFallback() {
        return unavailable("User service");
    }

    @RequestMapping(value = "/fleet-service", method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE})
    public ResponseEntity<Map<String, Object>> fleetServiceFallback() {
        return unavailable("Fleet service");
    }

    @RequestMapping(value = "/schedule-service", method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE})
    public ResponseEntity<Map<String, Object>> scheduleServiceFallback() {
        return unavailable("Schedule service");
    }

    @RequestMapping(value = "/maintenance-service", method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE})
    public ResponseEntity<Map<String, Object>> maintenanceServiceFallback() {
        return unavailable("Maintenance service");
    }

    @RequestMapping(value = "/alert-service", method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE})
    public ResponseEntity<Map<String, Object>> alertServiceFallback() {
        return unavailable("Alert service");
    }

    @RequestMapping(value = "/report-service", method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE})
    public ResponseEntity<Map<String, Object>> reportServiceFallback() {
        return unavailable("Report service");
    }

    @RequestMapping(value = "/approver-service", method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE})
    public ResponseEntity<Map<String, Object>> approverServiceFallback() {
        return unavailable("Approver service");
    }

    @RequestMapping(value = "/forecast-service", method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE})
    public ResponseEntity<Map<String, Object>> forecastServiceFallback() {
        return unavailable("Forecast service");
    }

    private ResponseEntity<Map<String, Object>> unavailable(String serviceName) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of(
                "message", serviceName + " is temporarily unavailable. Please try again in a moment.",
                "status", 503
        ));
    }
}
