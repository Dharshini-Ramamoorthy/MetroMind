package com.kce.kmrl.fleet.client;

import com.kce.kmrl.fleet.dto.MaintenanceTicketDto;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

@Component
public class MaintenanceServiceClient {

    private static final Logger log = LoggerFactory.getLogger(MaintenanceServiceClient.class);

    private static final Set<String> RESOLVED_STATUSES = Set.of("COMPLETED", "CANCELLED", "REJECTED");
    private static final ZoneId KOLKATA = ZoneId.of("Asia/Kolkata");

    private final RestTemplate restTemplate;
    private final String maintenanceServiceUrl;

    public MaintenanceServiceClient(
            RestTemplate restTemplate,
            @Value("${maintenance.service.url:http://maintenance-service:8084}") String maintenanceServiceUrl) {
        this.restTemplate = restTemplate;
        this.maintenanceServiceUrl = maintenanceServiceUrl;
    }

    /**
     * Queries maintenance-service for active/due maintenance tickets.
     * Distinguishes a successful empty response ({@code available=true}) from
     * a dependency failure ({@code available=false}) without swallowing exceptions
     * before Resilience4j retry/circuit-breaker handling.
     */
    @Retry(name = "maintenanceService")
    @CircuitBreaker(name = "maintenanceService", fallbackMethod = "fallbackFetchActiveMaintenanceTrains")
    public MaintenanceCheckResult fetchActiveMaintenanceTrains() {
        String url = maintenanceServiceUrl + "/api/v1/maintenance/tickets";

        HttpHeaders headers = new HttpHeaders();
        headers.set("X-User-Id", "fleet-service");
        headers.set("X-User-Role", "SADA");
        HttpEntity<Void> entity = new HttpEntity<>(headers);

        ResponseEntity<MaintenanceTicketDto[]> response = restTemplate.exchange(
                url, HttpMethod.GET, entity, MaintenanceTicketDto[].class);

        MaintenanceTicketDto[] tickets = response.getBody();
        if (tickets == null) {
            return MaintenanceCheckResult.available(Collections.emptySet());
        }

        LocalDate today = LocalDate.now(KOLKATA);
        Set<String> result = new HashSet<>();
        for (MaintenanceTicketDto ticket : tickets) {
            if (ticket == null || ticket.getTrainNumber() == null || ticket.getStatus() == null) {
                continue;
            }
            String status = ticket.getStatus().trim().toUpperCase();
            if (RESOLVED_STATUSES.contains(status)) {
                continue;
            }

            String trainNum = ticket.getTrainNumber().trim().toUpperCase();
            if ("SCHEDULED".equals(status) || "ROUTINE_CHECK".equalsIgnoreCase(ticket.getRepairType())) {
                if (ticket.getPlannedMaintenanceDate() != null && !ticket.getPlannedMaintenanceDate().isBlank()) {
                    try {
                        String rawDate = ticket.getPlannedMaintenanceDate().trim();
                        if (rawDate.length() > 10) {
                            rawDate = rawDate.substring(0, 10);
                        }
                        LocalDate pDate = LocalDate.parse(rawDate);
                        if (!today.isBefore(pDate)) {
                            result.add(trainNum);
                        }
                    } catch (Exception e) {
                        log.warn("Could not parse plannedMaintenanceDate '{}' for train {}, treating as active restriction.",
                                ticket.getPlannedMaintenanceDate(), trainNum);
                        result.add(trainNum);
                    }
                } else {
                    result.add(trainNum);
                }
            } else {
                result.add(trainNum);
            }
        }
        return MaintenanceCheckResult.available(result);
    }

    @SuppressWarnings("unused")
    private MaintenanceCheckResult fallbackFetchActiveMaintenanceTrains(Throwable ex) {
        log.warn("Maintenance service unavailable at {} ({}): {}. Maintenance status cannot be verified.",
                maintenanceServiceUrl, ex.getClass().getSimpleName(), ex.getMessage());
        return MaintenanceCheckResult.unavailable();
    }

    public static final class MaintenanceCheckResult {
        private final boolean available;
        private final Set<String> activeTrainIds;

        private MaintenanceCheckResult(boolean available, Set<String> activeTrainIds) {
            this.available = available;
            this.activeTrainIds = Collections.unmodifiableSet(activeTrainIds);
        }

        public static MaintenanceCheckResult available(Set<String> activeTrainIds) {
            return new MaintenanceCheckResult(true, activeTrainIds == null ? Collections.emptySet() : activeTrainIds);
        }

        public static MaintenanceCheckResult unavailable() {
            return new MaintenanceCheckResult(false, Collections.emptySet());
        }

        public boolean isAvailable() {
            return available;
        }

        public Set<String> getActiveTrainIds() {
            return activeTrainIds;
        }
    }
}
