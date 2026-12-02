package com.kce.kmrl.schedule.client;

import com.kce.kmrl.schedule.dto.MaintenanceTicketDto;
import com.kce.kmrl.schedule.exception.DependentServiceUnavailableException;
import com.kce.kmrl.schedule.util.TimeUtil;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Component
public class ResilientMaintenanceClient {

    private static final Logger log = LoggerFactory.getLogger(ResilientMaintenanceClient.class);

    private static final Set<String> RESOLVED_STATUSES = Set.of("COMPLETED", "CANCELLED", "REJECTED");

    private final MaintenanceClient maintenanceClient;

    @Lazy
    @Autowired
    private ResilientMaintenanceClient self;

    public ResilientMaintenanceClient(MaintenanceClient maintenanceClient) {
        this.maintenanceClient = maintenanceClient;
    }

    /**
     * Checks whether the given train has an open/due maintenance ticket for {@code targetServiceDate}.
     * Fails safe (returns {@code true}) if maintenance-service is unavailable so unverified trains
     * are never assigned.
     */
    public boolean hasOpenTicket(String trainId, String trainNumber, String targetServiceDate) {
        ResilientMaintenanceClient client = (self != null) ? self : this;
        MaintenanceCheckResult result;
        try {
            result = client.fetchActiveMaintenanceTrains(targetServiceDate);
        } catch (Exception ex) {
            log.warn("Maintenance check failed for {} on {}: {}", trainNumber != null ? trainNumber : trainId, targetServiceDate, ex.getMessage());
            result = MaintenanceCheckResult.unavailable();
        }
        if (result == null || !result.isAvailable()) {
            log.warn("Treating train {} as maintenance-blocked for {}: maintenance-service unavailable.",
                    trainNumber != null ? trainNumber : trainId, targetServiceDate);
            return true;
        }
        Set<String> blocked = result.getActiveTrainIds();
        if (blocked.isEmpty()) return false;

        String tId = trainId != null ? trainId.trim().toUpperCase() : "";
        String tNum = trainNumber != null ? trainNumber.trim().toUpperCase() : "";
        return blocked.contains(tId) || blocked.contains(tNum);
    }

    public boolean hasOpenTicket(String trainId, String trainNumber) {
        return hasOpenTicket(trainId, trainNumber, TimeUtil.today());
    }

    /**
     * Returns active/due maintenance train identifiers for today or throws
     * {@link DependentServiceUnavailableException} when maintenance-service cannot be reached.
     */
    public Set<String> findTrainsWithActiveTickets() {
        return findTrainsWithActiveTickets(TimeUtil.today());
    }

    /**
     * Returns active/due maintenance train identifiers or throws
     * {@link DependentServiceUnavailableException} when maintenance-service cannot be reached.
     */
    public Set<String> findTrainsWithActiveTickets(String targetServiceDate) {
        ResilientMaintenanceClient client = (self != null) ? self : this;
        MaintenanceCheckResult result = client.fetchActiveMaintenanceTrains(targetServiceDate);
        if (result == null || !result.isAvailable()) {
            throw new DependentServiceUnavailableException(
                    "Maintenance service is unavailable; cannot verify train maintenance status for " + targetServiceDate + ".");
        }
        return result.getActiveTrainIds();
    }

    @Retry(name = "maintenanceService")
    @CircuitBreaker(name = "maintenanceService", fallbackMethod = "fallbackFetchActiveMaintenanceTrains")
    public MaintenanceCheckResult fetchActiveMaintenanceTrains(String targetServiceDate) {
        List<MaintenanceTicketDto> tickets = maintenanceClient.getAllTickets();
        if (tickets == null) {
            throw new DependentServiceUnavailableException("Maintenance service returned a null ticket list.");
        }

        LocalDate targetDate;
        try {
            targetDate = (targetServiceDate != null && !targetServiceDate.isBlank())
                    ? LocalDate.parse(targetServiceDate.trim())
                    : TimeUtil.todayDate();
        } catch (Exception e) {
            targetDate = TimeUtil.todayDate();
        }

        Set<String> result = new HashSet<>();
        for (MaintenanceTicketDto ticket : tickets) {
            if (ticket == null || ticket.getTrainNumber() == null || ticket.getStatus() == null) continue;
            String status = ticket.getStatus().trim().toUpperCase();
            if (RESOLVED_STATUSES.contains(status)) continue;

            String trainNum = ticket.getTrainNumber().trim().toUpperCase();

            if ("SCHEDULED".equals(status) || "ROUTINE_CHECK".equalsIgnoreCase(ticket.getRepairType())) {
                if (ticket.getPlannedMaintenanceDate() != null && !ticket.getPlannedMaintenanceDate().isBlank()) {
                    try {
                        String rawDate = ticket.getPlannedMaintenanceDate().trim();
                        if (rawDate.length() > 10) rawDate = rawDate.substring(0, 10);
                        LocalDate pDate = LocalDate.parse(rawDate);
                        if (!targetDate.isBefore(pDate)) {
                            result.add(trainNum);
                        }
                    } catch (Exception e) {
                        log.warn("Could not parse plannedMaintenanceDate '{}' for train {}, treating as maintenance-blocked.",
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
    private MaintenanceCheckResult fallbackFetchActiveMaintenanceTrains(String targetServiceDate, Throwable ex) {
        log.warn("maintenance-service unreachable while resolving active maintenance tickets for {} ({}): {}",
                targetServiceDate, ex.getClass().getSimpleName(), ex.getMessage());
        return MaintenanceCheckResult.unavailable();
    }

    @Retry(name = "maintenanceService")
    @CircuitBreaker(name = "maintenanceService", fallbackMethod = "fallbackMarkTrainPulled")
    public void markTrainPulled(String trainNumber) {
        maintenanceClient.markTrainPulled(trainNumber);
    }

    @SuppressWarnings("unused")
    private void fallbackMarkTrainPulled(String trainNumber, Throwable ex) {
        log.warn("maintenance-service unreachable while marking train {} pulled: {}",
                trainNumber, ex.getMessage());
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
