package com.kce.kmrl.fleet.client;

import com.kce.kmrl.fleet.dto.ScheduleTripDto;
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
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Component
public class ScheduleServiceClient {

    private static final Logger log = LoggerFactory.getLogger(ScheduleServiceClient.class);

    private static final Set<String> IN_PROGRESS_STATUSES = Set.of("ACTIVE", "DELAYED");
    private static final ZoneId KOLKATA = ZoneId.of("Asia/Kolkata");

    private final RestTemplate restTemplate;
    private final String scheduleServiceUrl;

    public ScheduleServiceClient(
            RestTemplate restTemplate,
            @Value("${schedule.service.url:http://schedule-service:8086}") String scheduleServiceUrl) {
        this.restTemplate = restTemplate;
        this.scheduleServiceUrl = scheduleServiceUrl;
    }

    /**
     * Fetches trips for the given service date from schedule-service.
     * Distinguishes a successful empty response ({@code available=true}) from
     * a failed/unavailable dependency ({@code available=false}).
     */
    @Retry(name = "scheduleService")
    @CircuitBreaker(name = "scheduleService", fallbackMethod = "fallbackFetchTripsForDate")
    public ScheduleTripsResult fetchTripsForDate(LocalDate serviceDate) {
        String dateStr = (serviceDate != null ? serviceDate : LocalDate.now(KOLKATA)).toString();
        String url = scheduleServiceUrl + "/api/v1/schedule/trips/date/" + dateStr;

        HttpHeaders headers = new HttpHeaders();
        headers.set("X-User-Id", "fleet-service");
        headers.set("X-User-Role", "SYSTEM");
        HttpEntity<Void> entity = new HttpEntity<>(headers);

        ResponseEntity<ScheduleTripDto[]> response = restTemplate.exchange(
                url, HttpMethod.GET, entity, ScheduleTripDto[].class);

        ScheduleTripDto[] trips = response.getBody();
        if (trips == null || trips.length == 0) {
            return ScheduleTripsResult.available(Collections.emptyList());
        }
        return ScheduleTripsResult.available(Arrays.asList(trips));
    }

    /**
     * Convenience wrapper for NightYardEnforcer that extracts train IDs with
     * ACTIVE/DELAYED trips while preserving availability status.
     */
    public ScheduleCheckResult findInProgressTrainIdsResult() {
        ScheduleTripsResult tripsResult = fetchTripsForDate(LocalDate.now(KOLKATA));
        if (!tripsResult.isAvailable()) {
            return ScheduleCheckResult.unavailable();
        }
        Set<String> protectedIds = new HashSet<>();
        for (ScheduleTripDto trip : tripsResult.getTrips()) {
            if (trip == null || trip.getAssignedTrainId() == null || trip.getStatus() == null) {
                continue;
            }
            if (IN_PROGRESS_STATUSES.contains(trip.getStatus().trim().toUpperCase())) {
                protectedIds.add(trip.getAssignedTrainId().trim().toUpperCase());
            }
        }
        return ScheduleCheckResult.available(protectedIds);
    }

    @SuppressWarnings("unused")
    private ScheduleTripsResult fallbackFetchTripsForDate(LocalDate serviceDate, Throwable ex) {
        log.warn("Schedule service unavailable at {} ({}): {}. Active trip status cannot be verified.",
                scheduleServiceUrl, ex.getClass().getSimpleName(), ex.getMessage());
        return ScheduleTripsResult.unavailable();
    }

    public static final class ScheduleTripsResult {
        private final boolean available;
        private final List<ScheduleTripDto> trips;

        private ScheduleTripsResult(boolean available, List<ScheduleTripDto> trips) {
            this.available = available;
            this.trips = Collections.unmodifiableList(trips);
        }

        public static ScheduleTripsResult available(List<ScheduleTripDto> trips) {
            return new ScheduleTripsResult(true, trips == null ? Collections.emptyList() : trips);
        }

        public static ScheduleTripsResult unavailable() {
            return new ScheduleTripsResult(false, Collections.emptyList());
        }

        public boolean isAvailable() { return available; }
        public List<ScheduleTripDto> getTrips() { return trips; }
    }

    public static final class ScheduleCheckResult {
        private final boolean available;
        private final Set<String> trainIds;

        private ScheduleCheckResult(boolean available, Set<String> trainIds) {
            this.available = available;
            this.trainIds = Collections.unmodifiableSet(trainIds);
        }

        public static ScheduleCheckResult available(Set<String> trainIds) {
            return new ScheduleCheckResult(true, trainIds == null ? Collections.emptySet() : trainIds);
        }

        public static ScheduleCheckResult unavailable() {
            return new ScheduleCheckResult(false, Collections.emptySet());
        }

        public boolean isAvailable() { return available; }
        public Set<String> getTrainIds() { return trainIds; }
    }
}
