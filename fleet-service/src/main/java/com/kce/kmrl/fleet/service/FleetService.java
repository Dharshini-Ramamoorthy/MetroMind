package com.kce.kmrl.fleet.service;

import com.kce.kmrl.fleet.client.MaintenanceServiceClient;
import com.kce.kmrl.fleet.client.MaintenanceServiceClient.MaintenanceCheckResult;
import com.kce.kmrl.fleet.client.ScheduleServiceClient;
import com.kce.kmrl.fleet.client.ScheduleServiceClient.ScheduleTripsResult;
import com.kce.kmrl.fleet.config.FleetProperties;
import com.kce.kmrl.fleet.dto.FleetOverrideRequest;
import com.kce.kmrl.fleet.dto.FleetSummaryDto;
import com.kce.kmrl.fleet.dto.ScheduleTripDto;
import com.kce.kmrl.fleet.dto.TrackGroupDto;
import com.kce.kmrl.fleet.exception.DependentServiceUnavailableException;
import com.kce.kmrl.fleet.exception.InvalidRequestException;
import com.kce.kmrl.fleet.exception.TrainNotFoundException;
import com.kce.kmrl.fleet.model.AuditLedgerEntry;
import com.kce.kmrl.fleet.model.TrainAsset;
import com.kce.kmrl.fleet.model.TrainStatus;
import com.kce.kmrl.fleet.repository.AuditLedgerRepository;
import com.kce.kmrl.fleet.repository.TrainAssetRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class FleetService {

    private static final Logger log = LoggerFactory.getLogger(FleetService.class);
    private static final ZoneId KOLKATA = ZoneId.of("Asia/Kolkata");
    private static final Set<String> NON_BLOCKING_TRIP_STATUSES = Set.of(
            "CANCELLED", "COMPLETED", "DRAFT", "REJECTED", "MISSED");
    private static final DateTimeFormatter AM_PM_TIME = new DateTimeFormatterBuilder()
            .parseCaseInsensitive()
            .appendPattern("h:mm a")
            .toFormatter(Locale.ENGLISH);

    private static final Comparator<TrainAsset> LEAST_MILEAGE_FIRST = Comparator
            .comparing(TrainAsset::getTotalMileageKm, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(TrainAsset::getHealthIndex, Comparator.nullsLast(Comparator.reverseOrder()));

    private final TrainAssetRepository trainRepository;
    private final AuditLedgerRepository ledgerRepository;
    private final MaintenanceServiceClient maintenanceServiceClient;
    private final ScheduleServiceClient scheduleServiceClient;
    private final RestTemplate restTemplate;
    private final FleetProperties properties;
    private final String approverServiceUrl;
    private final Object auditChainLock = new Object();

    @Autowired(required = false)
    private MongoTemplate mongoTemplate;

    @Value("${internal.service-secret:}")
    private String internalServiceSecret;

    public FleetService(TrainAssetRepository trainRepository,
                        AuditLedgerRepository ledgerRepository,
                        MaintenanceServiceClient maintenanceServiceClient,
                        ScheduleServiceClient scheduleServiceClient,
                        RestTemplate restTemplate,
                        FleetProperties properties,
                        @Value("${approver.service.url:http://approver-service:8088}") String approverServiceUrl) {
        this.trainRepository = trainRepository;
        this.ledgerRepository = ledgerRepository;
        this.maintenanceServiceClient = maintenanceServiceClient;
        this.scheduleServiceClient = scheduleServiceClient;
        this.restTemplate = restTemplate;
        this.properties = properties;
        this.approverServiceUrl = approverServiceUrl;
    }

    public FleetSummaryDto getFleetSummary() {
        List<TrainAsset> all = trainRepository.findAll();
        MaintenanceCheckResult maintResult = maintenanceServiceClient.fetchActiveMaintenanceTrains();
        List<TrainAsset> maintenance = classifyTrainsInMaintenance(all, maintResult);
        Set<String> maintenanceIds = maintenance.stream().map(TrainAsset::getId).collect(Collectors.toSet());

        long activeCount = all.stream()
                .filter(t -> !maintenanceIds.contains(t.getId()) && t.getStatus() == TrainStatus.IN_SERVICE)
                .count();

        long total = all.size();
        long maintenanceCount = maintenance.size();
        long standbyCount = Math.max(0, total - activeCount - maintenanceCount);

        return new FleetSummaryDto(activeCount, standbyCount, maintenanceCount, total);
    }

    public List<TrackGroupDto> getYardTrackGroups() {
        List<TrainAsset> all = trainRepository.findAll();
        MaintenanceCheckResult maintResult = maintenanceServiceClient.fetchActiveMaintenanceTrains();
        List<TrainAsset> maintenance = classifyTrainsInMaintenance(all, maintResult);
        Set<String> maintenanceIds = maintenance.stream().map(TrainAsset::getId).collect(Collectors.toSet());

        List<TrainAsset> active = all.stream()
                .filter(t -> !maintenanceIds.contains(t.getId()) && t.getStatus() == TrainStatus.IN_SERVICE)
                .collect(Collectors.toList());

        Set<String> activeIds = active.stream().map(TrainAsset::getId).collect(Collectors.toSet());

        List<TrainAsset> standby = all.stream()
                .filter(t -> !maintenanceIds.contains(t.getId()) && !activeIds.contains(t.getId()))
                .sorted(LEAST_MILEAGE_FIRST)
                .collect(Collectors.toList());

        return Arrays.asList(
            new TrackGroupDto("Mainline Operational Corridor (Active Sets)", active),
            new TrackGroupDto("Muttom Yard Staging Bays (Standby Reserve Sets)", standby),
            new TrackGroupDto("Muttom Workshop Overhaul Bays (Servicing Sets)", maintenance)
        );
    }

    public List<TrainAsset> getStandbyTrains() {
        List<TrainAsset> all = trainRepository.findAll();
        MaintenanceCheckResult maintResult = maintenanceServiceClient.fetchActiveMaintenanceTrains();
        Set<String> maintenanceIds = classifyTrainsInMaintenance(all, maintResult).stream()
                .map(TrainAsset::getId)
                .collect(Collectors.toSet());

        return all.stream()
                .filter(t -> !maintenanceIds.contains(t.getId())
                        && t.getStatus() != TrainStatus.IN_SERVICE
                        && t.getStatus() != TrainStatus.IN_MAINTENANCE)
                .sorted(LEAST_MILEAGE_FIRST)
                .collect(Collectors.toList());
    }

    public TrainAsset getTrainById(String id) {
        return trainRepository.findById(id)
                .orElseThrow(() -> new TrainNotFoundException("Train not found: " + id));
    }

    /**
     * Checks whether a train is available for the requested [start, end) window.
     *
     * <p>Validation: rejects blank/unparseable timestamps or intervals where end is not
     * strictly after start with {@link InvalidRequestException}.
     *
     * <p>Limitation: the HTTP endpoint accepts time strings without a separate serviceDate
     * parameter. If ISO datetimes are supplied, that date is checked; if time-of-day strings
     * (e.g. "06:00" or "6:00 AM") are supplied, overlap is checked against today's schedule
     * in Asia/Kolkata.
     */
    public boolean isTrainAvailable(String trainId, String start, String end) {
        return isTrainAvailable(trainId, start, end, null, null);
    }

    public boolean isTrainAvailable(String trainId, String start, String end, String excludeTripId) {
        return isTrainAvailable(trainId, start, end, excludeTripId, null);
    }

    public boolean isTrainAvailable(String trainId, String start, String end, String excludeTripId, String serviceDate) {
        ParsedTimePoint startPoint = parseTimePoint(start, "start");
        ParsedTimePoint endPoint = parseTimePoint(end, "end");

        if (startPoint.hasDate() != endPoint.hasDate()) {
            throw new InvalidRequestException(
                    "Availability start and end must both be ISO date-times or both be time-of-day values.");
        }

        LocalDateTime reqStartDateTime;
        LocalDateTime reqEndDateTime;

        if (startPoint.hasDate()) {
            reqStartDateTime = startPoint.dateTime;
            reqEndDateTime = endPoint.dateTime;
            if (!reqEndDateTime.isAfter(reqStartDateTime)) {
                throw new InvalidRequestException("Availability end time must be after start time.");
            }
            if (ChronoUnit.DAYS.between(reqStartDateTime.toLocalDate(), reqEndDateTime.toLocalDate()) > 7) {
                throw new InvalidRequestException("Availability window cannot span more than 7 days.");
            }
        } else {
            if (serviceDate != null && !serviceDate.isBlank()) {
                LocalDate date = LocalDate.parse(serviceDate);
                reqStartDateTime = date.atStartOfDay().plusMinutes(startPoint.minutesOfDay);
                reqEndDateTime = date.atStartOfDay().plusMinutes(endPoint.minutesOfDay);
            } else {
                if (endPoint.minutesOfDay <= startPoint.minutesOfDay) {
                throw new InvalidRequestException(
                        "Availability end time must be after start time (use ISO date-times for cross-midnight windows).");
            }
                LocalDate today = LocalDate.now(KOLKATA);
                reqStartDateTime = today.atStartOfDay().plusMinutes(startPoint.minutesOfDay);
                reqEndDateTime = today.atStartOfDay().plusMinutes(endPoint.minutesOfDay);
            }
        }

        TrainAsset train = resolveTrainByIdOrNumber(trainId);

        MaintenanceCheckResult maintResult = maintenanceServiceClient.fetchActiveMaintenanceTrains();
        if (!maintResult.isAvailable()) {
            log.warn("Train {} availability check failed safely: maintenance-service is unavailable.", trainId);
            return false;
        }
        if (train.getStatus() == TrainStatus.IN_MAINTENANCE
                || matchesAnyIdentifier(train, maintResult.getActiveTrainIds())) {
            return false;
        }

        LocalDate startDate = reqStartDateTime.toLocalDate();
        LocalDate endDate = reqEndDateTime.toLocalDate();

        for (LocalDate d = startDate; !d.isAfter(endDate); d = d.plusDays(1)) {
            ScheduleTripsResult tripsResult = scheduleServiceClient.fetchTripsForDate(d);
            if (!tripsResult.isAvailable()) {
                log.warn("Train {} availability check failed safely: schedule-service is unavailable for {}.",
                        trainId, d);
                return false;
            }
            if (hasOverlappingTrip(tripsResult.getTrips(), train, d, reqStartDateTime, reqEndDateTime, excludeTripId)) {
                return false;
            }
        }
        return true;
    }

    private boolean hasOverlappingTrip(List<ScheduleTripDto> trips, TrainAsset train, LocalDate tripDate,
                                       LocalDateTime reqStart, LocalDateTime reqEnd, String excludeTripId) {
        for (ScheduleTripDto trip : trips) {
            if (trip == null
                    || (excludeTripId != null && excludeTripId.equals(trip.getId()))
                    || !isTripAssignedToTrain(trip, train)) {
                continue;
            }
            String status = trip.getStatus() != null ? trip.getStatus().trim().toUpperCase(Locale.ROOT) : "";
            if (NON_BLOCKING_TRIP_STATUSES.contains(status)) {
                continue;
            }
            Integer tripStartMin = resolveTripMinutes(trip.getStartMinutes(), trip.getStartTime());
            Integer tripEndMin = resolveTripMinutes(trip.getEndMinutes(), trip.getEndTime());
            if (tripStartMin == null || tripEndMin == null) {
                log.warn("Trip {} assigned to {} lacks timing bounds; treating as conflicting.",
                        trip.getTripCode(), train.getId());
                return true;
            }
            LocalDateTime tripStart = tripDate.atStartOfDay().plusMinutes(tripStartMin);
            LocalDateTime tripEnd = tripEndMin > tripStartMin
                    ? tripDate.atStartOfDay().plusMinutes(tripEndMin)
                    : tripDate.plusDays(1).atStartOfDay().plusMinutes(tripEndMin);

            if (reqStart.isBefore(tripEnd) && tripStart.isBefore(reqEnd)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Explicit maintenance reconciliation job. Never runs inside GET endpoints.
     * Only transitions IN_MAINTENANCE -> STANDBY when maintenance-service responds
     * successfully and confirms the train no longer has an active maintenance ticket.
     */
    @Scheduled(fixedRateString = "${fleet.maintenance.reconcile-interval-ms:300000}")
    public int reconcileStaleMaintenanceTrains() {
        List<TrainAsset> inMaintenance = trainRepository.findByStatus(TrainStatus.IN_MAINTENANCE);
        if (inMaintenance.isEmpty()) {
            return 0;
        }

        MaintenanceCheckResult maintResult = maintenanceServiceClient.fetchActiveMaintenanceTrains();
        if (!maintResult.isAvailable()) {
            log.warn("Maintenance reconciliation skipped: maintenance-service unavailable; preserving {} IN_MAINTENANCE train(s).",
                    inMaintenance.size());
            return 0;
        }

        int reconciled = 0;
        for (TrainAsset train : inMaintenance) {
            if (!matchesAnyIdentifier(train, maintResult.getActiveTrainIds())) {
                TrainAsset updatedTrain = null;
                if (mongoTemplate != null) {
                    Query q = Query.query(Criteria.where("_id").is(train.getId())
                            .and("status").is(TrainStatus.IN_MAINTENANCE));
                    Update u = new Update()
                            .set("status", TrainStatus.STANDBY)
                            .set("currentDepot", properties.getDepot().getStandbyDepot())
                            .set("track", properties.getDepot().getStandbyDefaultTrack())
                            .set("assignedTripCode", null)
                            .set("assignedRoute", null);
                    updatedTrain = mongoTemplate.findAndModify(
                            q, u, FindAndModifyOptions.options().returnNew(true), TrainAsset.class);
                } else {
                    train.setStatus(TrainStatus.STANDBY);
                    train.setCurrentDepot(properties.getDepot().getStandbyDepot());
                    train.setTrack(properties.getDepot().getStandbyDefaultTrack());
                    train.setAssignedTripCode(null);
                    train.setAssignedRoute(null);
                    updatedTrain = trainRepository.save(train);
                }
                if (updatedTrain != null) {
                    logAuditEntry(updatedTrain.getTrainNumber(), "IN_MAINTENANCE -> STANDBY", "MAINTENANCE_RECONCILE");
                    reconciled++;
                    log.info("Reconciled train {} from IN_MAINTENANCE -> STANDBY (no active maintenance tickets).",
                            updatedTrain.getId());
                }
            }
        }
        return reconciled;
    }

    public List<AuditLedgerEntry> getAuditLedger() {
        List<AuditLedgerEntry> entries = ledgerRepository.findAll();
        for (AuditLedgerEntry entry : entries) {
            if (entry.getPreviousHash() != null && !verifyAuditEntryHash(entry)) {
                log.warn("Audit ledger integrity mismatch detected for entry {} (train={}).",
                        entry.getId(), entry.getTrainNumber());
            }
        }
        return entries;
    }

    public Page<AuditLedgerEntry> getAuditLedger(int page, int size) {
        if (page < 0) {
            throw new InvalidRequestException("Page must be zero or greater.");
        }
        if (size < 1 || size > 200) {
            throw new InvalidRequestException("Page size must be between 1 and 200.");
        }
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "timestamp"));
        Page<AuditLedgerEntry> entries = ledgerRepository.findAllByOrderByTimestampDesc(pageable);
        entries.getContent().forEach(entry -> {
            if (entry.getPreviousHash() != null && !verifyAuditEntryHash(entry)) {
                log.warn("Audit ledger integrity mismatch detected for entry {} (train={}).",
                        entry.getId(), entry.getTrainNumber());
            }
        });
        return entries;
    }

    public boolean verifyAuditEntryHash(AuditLedgerEntry entry) {
        if (entry == null || entry.getHash() == null || entry.getPreviousHash() == null) {
            return false;
        }
        String expected = computeSha256Hash(
                entry.getId(), entry.getTimestamp(), entry.getTrainNumber(),
                entry.getVector(), entry.getOpCode(), entry.getPreviousHash());
        return expected.equals(entry.getHash());
    }

    private TrainAsset resolveTrainByIdOrNumber(String identifier) {
        return trainRepository.findById(identifier)
                .or(() -> trainRepository.findByTrainNumber(identifier))
                .orElseThrow(() -> new TrainNotFoundException("Train set not found: " + identifier));
    }

    public TrainAsset updateTrainStatus(String trainId, TrainStatus newStatus) {
        if (newStatus == null) {
            throw new InvalidRequestException("Train status is required.");
        }
        TrainAsset train = resolveTrainByIdOrNumber(trainId);
        TrainStatus oldStatus = train.getStatus();

        if (oldStatus == newStatus) {
            return train;
        }

        validateStatusTransition(train, oldStatus, newStatus);

        train.setStatus(newStatus);

        if (newStatus == TrainStatus.STANDBY) {
            if (oldStatus == TrainStatus.IN_MAINTENANCE) {
                train.setMileageAtLastServiceKm(train.getTotalMileageKm());
                log.info("Train {} serviced - mileage watermark reset to {} km.", trainId, train.getTotalMileageKm());
            }
            train.setCurrentDepot(properties.getDepot().getStandbyDepot());
            train.setTrack(properties.getDepot().getStandbyDefaultTrack());
            train.setAssignedTripCode(null);
            train.setAssignedRoute(null);
        } else if (newStatus == TrainStatus.IN_MAINTENANCE) {
            train.setCurrentDepot(properties.getDepot().getWorkshopDepot());
            train.setTrack(properties.getDepot().getWorkshopDefaultTrack());
            train.setAssignedTripCode(null);
            train.setAssignedRoute(null);
        } else if (newStatus == TrainStatus.IN_SERVICE) {
            train.setCurrentDepot(properties.getDepot().getMainlineDepot());
            train.setTrack(properties.getDepot().getMainlineDefaultTrack());
        }

        TrainAsset updated = trainRepository.save(train);
        String oldName = oldStatus != null ? oldStatus.name() : "UNKNOWN";
        logAuditEntry(updated.getTrainNumber(), oldName + " -> " + newStatus.name(), "AUTOMATED ENGINE");
        return updated;
    }

    private void validateStatusTransition(TrainAsset train, TrainStatus oldStatus, TrainStatus newStatus) {
        if (oldStatus == TrainStatus.IN_MAINTENANCE && newStatus == TrainStatus.IN_SERVICE) {
            throw new InvalidRequestException(
                    "Cannot transition train " + train.getId() + " directly from IN_MAINTENANCE to IN_SERVICE; return to STANDBY first.");
        }
        if (oldStatus == TrainStatus.IN_MAINTENANCE && newStatus == TrainStatus.STANDBY) {
            MaintenanceCheckResult maintResult = maintenanceServiceClient.fetchActiveMaintenanceTrains();
            if (maintResult == null || !maintResult.isAvailable()) {
                throw new DependentServiceUnavailableException(
                        "Maintenance service is unavailable; the train cannot be released from maintenance safely.");
            }
            if (matchesAnyIdentifier(train, maintResult.getActiveTrainIds())) {
                throw new InvalidRequestException(
                        "Cannot release train " + train.getId() + " to STANDBY while an active maintenance ticket exists.");
            }
        }
        if (oldStatus == TrainStatus.IN_SERVICE && newStatus == TrainStatus.STANDBY) {
            ScheduleServiceClient.ScheduleCheckResult schedResult = scheduleServiceClient.findInProgressTrainIdsResult();
            if (schedResult == null || !schedResult.isAvailable()) {
                throw new DependentServiceUnavailableException(
                        "Schedule service is unavailable; the train cannot be released to STANDBY safely.");
            }
            if (schedResult.getTrainIds() != null) {
                String idNorm = normalizeId(train.getId());
                String numberNorm = normalizeId(train.getTrainNumber());
                boolean hasActiveTrip = schedResult.getTrainIds().stream()
                        .map(this::normalizeId)
                        .anyMatch(id -> id.equals(idNorm) || id.equals(numberNorm));
                if (hasActiveTrip) {
                    throw new InvalidRequestException(
                            "Cannot move train " + train.getId() + " to STANDBY while Schedule Service reports an active or delayed trip.");
                }
            }
        }
    }

    public TrainAsset assignTrainDuty(String trainId, String tripCode, String routeName) {
        if (tripCode == null || tripCode.isBlank()) {
            throw new InvalidRequestException("tripCode is required.");
        }
        if (routeName == null || routeName.isBlank()) {
            throw new InvalidRequestException("routeName is required.");
        }
        TrainAsset train = getTrainById(trainId);
        if (train.getStatus() != TrainStatus.STANDBY) {
            throw new InvalidRequestException(
                    "Only a STANDBY train can be assigned to a new duty. Current status: " + train.getStatus());
        }
        MaintenanceCheckResult maintenanceResult = maintenanceServiceClient.fetchActiveMaintenanceTrains();
        if (maintenanceResult == null || !maintenanceResult.isAvailable()) {
            throw new DependentServiceUnavailableException(
                    "Maintenance service is unavailable; train duty cannot be assigned safely.");
        }
        if (matchesAnyIdentifier(train, maintenanceResult.getActiveTrainIds())) {
            throw new InvalidRequestException(
                    "Train " + train.getId() + " has an active maintenance ticket and cannot be assigned.");
        }
        if (train.getAssignedTripCode() != null && !train.getAssignedTripCode().isBlank()
                && !train.getAssignedTripCode().equalsIgnoreCase(tripCode.trim())) {
            throw new InvalidRequestException(
                    "Train " + train.getId() + " is already assigned to trip " + train.getAssignedTripCode() + ".");
        }
        train.setAssignedTripCode(tripCode.trim());
        train.setAssignedRoute(routeName.trim());
        return trainRepository.save(train);
    }

    /**
     * Pure read-only classification of trains in the maintenance bucket.
     * Fails fast with {@link DependentServiceUnavailableException} if maintenance-service
     * is unavailable so unverified trains are never silently classified as standby/available.
     */
    private List<TrainAsset> classifyTrainsInMaintenance(List<TrainAsset> all, MaintenanceCheckResult maintResult) {
        if (!maintResult.isAvailable()) {
            throw new DependentServiceUnavailableException(
                    "Maintenance service is unavailable; train maintenance status cannot be verified.");
        }
        List<TrainAsset> maintenanceTrains = new ArrayList<>();
        for (TrainAsset train : all) {
            if (matchesAnyIdentifier(train, maintResult.getActiveTrainIds())
                    || train.getStatus() == TrainStatus.IN_MAINTENANCE) {
                maintenanceTrains.add(train);
            }
        }
        return maintenanceTrains;
    }

    private boolean isTripAssignedToTrain(ScheduleTripDto trip, TrainAsset train) {
        if (trip.getAssignedTrainId() == null || trip.getAssignedTrainId().isBlank()) {
            return false;
        }
        String assigned = trip.getAssignedTrainId().trim().toUpperCase();
        String id = train.getId() != null ? train.getId().trim().toUpperCase() : "";
        String number = train.getTrainNumber() != null ? train.getTrainNumber().trim().toUpperCase() : "";
        return assigned.equals(id) || (!number.isEmpty() && assigned.equals(number));
    }

    private Integer resolveTripMinutes(Integer explicitMinutes, String timeStr) {
        if (explicitMinutes != null) {
            return explicitMinutes;
        }
        if (timeStr == null || timeStr.isBlank()) {
            return null;
        }
        try {
            return parseTimePoint(timeStr, "tripTime").minutesOfDay;
        } catch (InvalidRequestException e) {
            return null;
        }
    }

    private ParsedTimePoint parseTimePoint(String raw, String fieldName) {
        if (raw == null || raw.isBlank()) {
            throw new InvalidRequestException(fieldName + " is required.");
        }
        String trimmed = raw.trim();
        try {
            LocalDateTime ldt = LocalDateTime.parse(trimmed);
            return new ParsedTimePoint(ldt, ldt.getHour() * 60 + ldt.getMinute());
        } catch (DateTimeParseException ignored) {
        }
        try {
            ZonedDateTime zdt = ZonedDateTime.parse(trimmed);
            LocalDateTime ldt = zdt.withZoneSameInstant(KOLKATA).toLocalDateTime();
            return new ParsedTimePoint(ldt, ldt.getHour() * 60 + ldt.getMinute());
        } catch (DateTimeParseException ignored) {
        }
        try {
            OffsetDateTime odt = OffsetDateTime.parse(trimmed);
            LocalDateTime ldt = odt.atZoneSameInstant(KOLKATA).toLocalDateTime();
            return new ParsedTimePoint(ldt, ldt.getHour() * 60 + ldt.getMinute());
        } catch (DateTimeParseException ignored) {
        }
        try {
            Instant instant = Instant.parse(trimmed);
            LocalDateTime ldt = LocalDateTime.ofInstant(instant, KOLKATA);
            return new ParsedTimePoint(ldt, ldt.getHour() * 60 + ldt.getMinute());
        } catch (DateTimeParseException ignored) {
        }
        try {
            LocalTime lt = LocalTime.parse(trimmed);
            return new ParsedTimePoint(null, lt.getHour() * 60 + lt.getMinute());
        } catch (DateTimeParseException ignored) {
        }
        try {
            LocalTime lt = LocalTime.parse(trimmed, AM_PM_TIME);
            return new ParsedTimePoint(null, lt.getHour() * 60 + lt.getMinute());
        } catch (DateTimeParseException ignored) {
        }
        throw new InvalidRequestException("Invalid " + fieldName + " format: '" + raw + "'. Expected HH:mm, h:mm a, or ISO-8601.");
    }

    private static final class ParsedTimePoint {
        private final LocalDateTime dateTime;
        private final int minutesOfDay;

        private ParsedTimePoint(LocalDateTime dateTime, int minutesOfDay) {
            this.dateTime = dateTime;
            this.minutesOfDay = minutesOfDay;
        }

        private boolean hasDate() {
            return dateTime != null;
        }
    }

    /**
     * Exact normalized matching against train ID or train number.
     * Avoids unsafe substring or digit-only matching (e.g. TS-01 must never match TS-010).
     */
    private boolean matchesAnyIdentifier(TrainAsset train, Set<String> activeTicketTrains) {
        if (train == null || activeTicketTrains == null || activeTicketTrains.isEmpty()) {
            return false;
        }

        String id = normalizeId(train.getId());
        String number = normalizeId(train.getTrainNumber());

        for (String active : activeTicketTrains) {
            String actNormalized = normalizeId(active);
            if (actNormalized.isEmpty()) {
                continue;
            }
            if ((!id.isEmpty() && id.equals(actNormalized))
                    || (!number.isEmpty() && number.equals(actNormalized))) {
                return true;
            }
        }
        return false;
    }

    private String normalizeId(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    public Map<String, Object> requestOverride(String trainId, FleetOverrideRequest request) {
        return requestOverride(trainId, request, null);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> requestOverride(String trainId, FleetOverrideRequest request, String idempotencyKey) {
        if (request == null || request.getTargetStatus() == null) {
            throw new InvalidRequestException("Target status is required for a fleet override request.");
        }
        if (request.getReason() == null || request.getReason().isBlank()) {
            throw new InvalidRequestException("A reason is required for a fleet override request.");
        }
        TrainAsset train = resolveTrainByIdOrNumber(trainId);
        TrainStatus originalStatus = train.getStatus();
        TrainStatus targetStatus = request.getTargetStatus();
        if (originalStatus == targetStatus) {
            throw new InvalidRequestException("Train " + train.getId() + " is already in status " + targetStatus + ".");
        }

        String baseUrl = approverServiceUrl != null ? approverServiceUrl.trim() : "http://approver-service:8088";
        if (baseUrl.endsWith("/")) {
            baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
        }
        String url = baseUrl + "/api/approver/tasks/submit";

        HttpHeaders headers = new HttpHeaders();
        headers.set("X-User-Id", "fleet-service");
        headers.set("X-User-Role", "SYSTEM");
        headers.set("Content-Type", "application/json");
        String resolvedIdempotencyKey = idempotencyKey != null && !idempotencyKey.isBlank()
                ? idempotencyKey.trim()
                : "FLEET_OVERRIDE:" + UUID.nameUUIDFromBytes(
                        (train.getId() + "|" + originalStatus + "|" + targetStatus + "|"
                                + request.getReason().trim()).getBytes(StandardCharsets.UTF_8));
        headers.set("Idempotency-Key", resolvedIdempotencyKey);
        if (internalServiceSecret != null && !internalServiceSecret.isBlank()) {
            headers.set("X-Gateway-Secret", internalServiceSecret);
        }

        Map<String, Object> metadata = new HashMap<>();
        metadata.put("originalStatus", originalStatus != null ? originalStatus.name() : "UNKNOWN");
        metadata.put("targetStatus", targetStatus.name());

        Map<String, Object> payload = new HashMap<>();
        payload.put("targetEntityId", train.getId());
        payload.put("requestType", "FLEET_OVERRIDE");
        payload.put("title", "Fleet Override Request (" + originalStatus + " -> " + targetStatus + ") for Train "
                + (train.getTrainNumber() != null ? train.getTrainNumber() : train.getId()));
        payload.put("description", request.getReason());
        payload.put("priority", "HIGH");
        payload.put("requestedBy", "fleet-service");
        payload.put("assignedApproverRole", "SADA");
        payload.put("metadata", metadata);

        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(payload, headers);

        try {
            @SuppressWarnings("rawtypes")
            ResponseEntity<Map> response = restTemplate.postForEntity(url, entity, Map.class);
            log.info("Submitted FLEET_OVERRIDE task ({} -> {}) for train {} to approver-service",
                    originalStatus, targetStatus, train.getId());
            logAuditEntry(train.getTrainNumber() != null ? train.getTrainNumber() : train.getId(),
                    originalStatus + " -> " + targetStatus + " (OVERRIDE_REQUESTED)", "APPROVER_TASK");
            return response.getBody() != null ? (Map<String, Object>) response.getBody()
                    : Map.of("status", "SUBMITTED", "trainId", train.getId(), "targetStatus", targetStatus.name());
        } catch (Exception e) {
            log.error("Failed to submit FLEET_OVERRIDE task for train {} to {}: {}", trainId, url, e.getMessage());
            throw new DependentServiceUnavailableException(
                    "Failed to submit fleet override request to approver-service: " + e.getMessage());
        }
    }

    private void logAuditEntry(String trainNumber, String vector, String opCode) {
        synchronized (auditChainLock) {
            String owner = UUID.randomUUID().toString();
            boolean distributedLock = mongoTemplate != null;
            Long sequence = distributedLock ? acquireAuditChainLease(owner) : null;
            if (distributedLock && sequence == null) {
                throw new DependentServiceUnavailableException(
                        "Fleet audit ledger is busy; the operation could not be safely audited. Please retry.");
            }
            try {
                String id = distributedLock
                        ? "L-" + String.format(Locale.ROOT, "%020d", sequence)
                        : "L-" + System.currentTimeMillis() + "-" + UUID.randomUUID().toString().substring(0, 4);
                String timestamp = LocalDateTime.now(KOLKATA).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
                String previousHash = resolvePreviousHash();
                String hash = computeSha256Hash(id, timestamp, trainNumber, vector, opCode, previousHash);
                AuditLedgerEntry entry = new AuditLedgerEntry(
                        id, timestamp, trainNumber, vector, opCode, previousHash, hash,
                        sequence != null ? sequence : 0L);
                ledgerRepository.save(entry);
            } finally {
                if (distributedLock) {
                    releaseAuditChainLease(owner);
                }
            }
        }
    }

    private Long acquireAuditChainLease(String owner) {
        for (int attempt = 0; attempt < 20; attempt++) {
            Instant now = Instant.now();
            Query query = Query.query(Criteria.where("_id").is("fleet-audit-chain")
                    .andOperator(new Criteria().orOperator(
                            Criteria.where("expiresAt").lte(now),
                            Criteria.where("expiresAt").exists(false))));
            Update update = new Update()
                    .set("owner", owner)
                    .set("expiresAt", now.plusSeconds(30))
                    .inc("sequence", 1L);
            try {
                Map<?, ?> lease = mongoTemplate.findAndModify(
                        query, update, FindAndModifyOptions.options().upsert(true).returnNew(true),
                        Map.class, "fleet_audit_chain_locks");
                if (lease != null && owner.equals(lease.get("owner"))
                        && lease.get("sequence") instanceof Number value) {
                    return value.longValue();
                }
            } catch (DuplicateKeyException anotherInstanceOwnsLease) {
                // Another instance owns the chain; briefly wait and retry.
            } catch (RuntimeException lockFailure) {
                log.error("Could not acquire distributed Fleet audit-chain lock.", lockFailure);
                return null;
            }
            try {
                Thread.sleep(50L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        return null;
    }

    private void releaseAuditChainLease(String owner) {
        try {
            Query query = Query.query(Criteria.where("_id").is("fleet-audit-chain").and("owner").is(owner));
            Update release = new Update().set("expiresAt", Instant.EPOCH).unset("owner");
            mongoTemplate.updateFirst(query, release, "fleet_audit_chain_locks");
        } catch (RuntimeException releaseFailure) {
            log.warn("Could not release distributed Fleet audit-chain lock; it will expire automatically.",
                    releaseFailure);
        }
    }

    private String resolvePreviousHash() {
        if (mongoTemplate != null) {
            Query sequenced = Query.query(Criteria.where("sequence").gt(0))
                    .with(Sort.by(Sort.Direction.DESC, "sequence")).limit(1);
            AuditLedgerEntry latest = mongoTemplate.findOne(sequenced, AuditLedgerEntry.class);
            if (latest == null) {
                Query legacy = new Query().with(Sort.by(Sort.Direction.DESC, "_id")).limit(1);
                latest = mongoTemplate.findOne(legacy, AuditLedgerEntry.class);
            }
            if (latest != null && latest.getHash() != null) {
                return latest.getHash();
            }
        } else {
            List<AuditLedgerEntry> all = ledgerRepository.findAll();
            if (!all.isEmpty()) {
                AuditLedgerEntry last = all.get(all.size() - 1);
                if (last.getHash() != null) {
                    return last.getHash();
                }
            }
        }
        return "GENESIS";
    }

    private String computeSha256Hash(String id, String timestamp, String trainNumber,
                                     String vector, String opCode, String previousHash) {
        String canonical = String.join("|",
                id != null ? id : "",
                timestamp != null ? timestamp : "",
                trainNumber != null ? trainNumber : "",
                vector != null ? vector : "",
                opCode != null ? opCode : "",
                previousHash != null ? previousHash : "");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] encoded = digest.digest(canonical.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(encoded.length * 2);
            for (byte b : encoded) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }
}
