package com.kce.kmrl.schedule.service;

import com.kce.kmrl.schedule.client.ResilientFleetClient;
import com.kce.kmrl.schedule.client.ResilientMaintenanceClient;
import com.kce.kmrl.schedule.client.ResilientMaintenanceClient.MaintenanceCheckResult;
import com.kce.kmrl.schedule.dto.TrainAssetDto;
import com.kce.kmrl.schedule.dto.WithdrawTrainResponse;
import com.kce.kmrl.schedule.model.ScheduleTrip;
import com.kce.kmrl.schedule.model.TripStatus;
import com.kce.kmrl.schedule.repository.ScheduleTripRepository;
import com.kce.kmrl.schedule.util.TimeUtil;
import com.kce.kmrl.schedule.util.TrainIdUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class DynamicScheduleEngine {

    private static final Logger log = LoggerFactory.getLogger(DynamicScheduleEngine.class);

    private final ScheduleTripRepository tripRepository;
    private final ResilientFleetClient fleetClient;
    private final ResilientMaintenanceClient maintenanceClient;
    private final ScheduleSafetyValidator safetyValidator;
    private final MongoTemplate mongoTemplate;

    public DynamicScheduleEngine(ScheduleTripRepository tripRepository,
                                 ResilientFleetClient fleetClient,
                                 ResilientMaintenanceClient maintenanceClient,
                                 ScheduleSafetyValidator safetyValidator) {
        this(tripRepository, fleetClient, maintenanceClient, safetyValidator, null);
    }

    @Autowired
    public DynamicScheduleEngine(ScheduleTripRepository tripRepository,
                                 ResilientFleetClient fleetClient,
                                 ResilientMaintenanceClient maintenanceClient,
                                 ScheduleSafetyValidator safetyValidator,
                                 MongoTemplate mongoTemplate) {
        this.tripRepository = tripRepository;
        this.fleetClient = fleetClient;
        this.maintenanceClient = maintenanceClient;
        this.safetyValidator = safetyValidator;
        this.mongoTemplate = mongoTemplate;
    }

    private TrainAssetDto selectBestStandbyTrainForTrip(ScheduleTrip trip, List<TrainAssetDto> standbyTrains,
                                                        List<ScheduleTrip> dayTrips) {
        if (standbyTrains == null || standbyTrains.isEmpty()) return null;

        MaintenanceCheckResult maintResult = maintenanceClient.fetchActiveMaintenanceTrains(trip.getServiceDate());
        if (maintResult == null || !maintResult.isAvailable()) {
            log.warn("Cannot select standby train for trip {} on {}: maintenance-service unavailable.",
                    trip.getTripCode(), trip.getServiceDate());
            return null;
        }
        Set<String> activeMaintenanceTickets = maintResult.getActiveTrainIds();

        List<TrainAssetDto> sortedCandidates = standbyTrains.stream()
                .filter(t -> t != null && t.getId() != null)
                .filter(t -> !"IN_MAINTENANCE".equalsIgnoreCase(t.getStatus()))
                .filter(t -> !TrainIdUtil.matchesMaintenanceSet(t, activeMaintenanceTickets))
                .sorted(Comparator.comparingLong(t -> t.getTotalMileageKm() != null ? t.getTotalMileageKm().longValue() : 0L))
                .collect(Collectors.toList());

        for (TrainAssetDto candidate : sortedCandidates) {
            if (!isCandidateSafeForTrip(candidate, trip, dayTrips)) {
                continue;
            }
            return candidate;
        }
        return null;
    }

    public ScheduleTrip generateAndAssignTrip(String tripCode, String routeName,
                                              String startTime, String endTime,
                                              int startMinutes, int endMinutes,
                                              String serviceDate) {
        String resolvedDate = (serviceDate != null && !serviceDate.isBlank()) ? serviceDate : TimeUtil.today();
        String id = "TR-" + resolvedDate + "-" + tripCode + "-" + UUID.randomUUID().toString().substring(0, 8);

        ScheduleTrip trip = new ScheduleTrip();
        trip.setId(id);
        trip.setTripCode(tripCode);
        trip.setRouteName(routeName);
        trip.setStartTime(startTime);
        trip.setEndTime(endTime);
        trip.setStartMinutes(startMinutes);
        trip.setEndMinutes(endMinutes);
        trip.setSeedGenerated(false);
        trip.setServiceDate(resolvedDate);

        List<TrainAssetDto> availableTrains = fleetClient.getAvailableTrains();
        List<ScheduleTrip> dayTrips = tripRepository.findByServiceDate(resolvedDate);
        TrainAssetDto best = selectBestStandbyTrainForTrip(trip, availableTrains, dayTrips);

        if (best != null) {
            String trainId = best.getId();
            String trainName = hasText(best.getTrainNumber()) ? best.getTrainNumber() : best.getId();
            trip.setAssignedTrainId(trainId);
            trip.setAssignedTrainName(trainName);
            trip.setAssignmentStatus("ASSIGNED");
            trip.setAssignmentReason("Assigned standby train " + trainName);
        } else {
            trip.setAssignedTrainId(null);
            trip.setAssignedTrainName("Train Not Assigned");
            trip.setAssignmentStatus("NOT_POSSIBLE");
            trip.setAssignmentReason("No feasible standby train found without overlap, maintenance, or continuity conflicts.");
        }

        return trip;
    }

    @Scheduled(fixedRate = 10000)
    public void evaluateDynamicTrips() {
        int currentMinutes = TimeUtil.nowMinutes();
        String today = TimeUtil.today();

        List<ScheduleTrip> todaysTrips = tripRepository.findByServiceDate(today);
        if (todaysTrips == null || todaysTrips.isEmpty()) return;

        List<TrainAssetDto> standbyTrains = null;
        try {
            standbyTrains = fleetClient.getStandbyTrains();
        } catch (Exception e) {
            log.warn("Could not fetch standby trains for dynamic evaluation: {}", e.getMessage());
        }

        for (ScheduleTrip trip : todaysTrips) {
            TripStatus status = trip.getStatus();
            if ((status == TripStatus.PLANNED || status == TripStatus.AWAITING_REPLACEMENT)
                    && currentMinutes >= trip.getStartMinutes()
                    && currentMinutes < trip.getEndMinutes()) {
                handleAutoDispatch(trip, standbyTrains, todaysTrips);
            } else if ((status == TripStatus.PLANNED || status == TripStatus.AWAITING_REPLACEMENT)
                    && currentMinutes >= trip.getEndMinutes()) {
                handleMissed(trip);
            } else if ((status == TripStatus.ACTIVE || status == TripStatus.DELAYED)
                    && trip.getActualEndMinutes() != null
                    && currentMinutes >= trip.getActualEndMinutes()) {
                // Do not mark a train trip COMPLETED from its timetable estimate.
                // Completion requires an actual end-time confirmation from operations.
                handleAutoComplete(trip);
            }
        }
    }

    private Integer resolveDelayedEndMinutes(ScheduleTrip trip) {
        if (trip.getActualEndMinutes() != null && trip.getActualEndMinutes() > trip.getEndMinutes()) {
            return trip.getActualEndMinutes();
        }
        if (trip.getDelayMinutes() != null && trip.getDelayMinutes() > 0) {
            return trip.getEndMinutes() + trip.getDelayMinutes();
        }
        return null;
    }

    private boolean tryClaimTripTransition(ScheduleTrip trip, TripStatus expectedStatus,
                                           TripStatus targetStatus, Map<String, Object> extraFields) {
        if (trip == null || trip.getId() == null) return false;
        if (mongoTemplate != null) {
            Query query = Query.query(Criteria.where("_id").is(trip.getId()).and("status").is(expectedStatus));
            Update update = new Update()
                    .set("status", targetStatus)
                    .set("changedAt", Instant.now());
            if (extraFields != null) {
                extraFields.forEach(update::set);
            }
            ScheduleTrip claimed = mongoTemplate.findAndModify(
                    query, update, FindAndModifyOptions.options().returnNew(true), ScheduleTrip.class);
            return claimed != null;
        }
        synchronized (trip.getId().intern()) {
            if (trip.getStatus() != expectedStatus) {
                return false;
            }
            trip.setStatus(targetStatus);
            trip.setChangedAt(Instant.now());
            return true;
        }
    }

    private void handleMissed(ScheduleTrip trip) {
        TripStatus expected = trip.getStatus();
        if (!tryClaimTripTransition(trip, expected, TripStatus.MISSED, null)) {
            return;
        }
        trip.setStatus(TripStatus.MISSED);
        if (mongoTemplate == null) {
            tripRepository.save(trip);
        }
        log.warn("Trip {} passed without dispatch; marked MISSED.", trip.getTripCode());
    }

    private void handleAutoDispatch(ScheduleTrip trip, List<TrainAssetDto> standbyTrains, List<ScheduleTrip> todaysTrips) {
        TripStatus originalStatus = trip.getStatus();
        String trainId = trip.getAssignedTrainId();
        String trainName = trip.getAssignedTrainName();
        boolean newlyAssigned = false;

        if (!hasText(trainId)) {
            TrainAssetDto best = selectBestStandbyTrainForTrip(trip, standbyTrains, todaysTrips);
            if (best != null) {
                trainId = best.getId();
                trainName = hasText(best.getTrainNumber()) ? best.getTrainNumber() : best.getId();
                newlyAssigned = true;
            }
        }

        if (hasText(trainId)) {
            boolean available = false;
            try {
                available = fleetClient.checkTrainAvailability(trainId, trip.getStartTime(), trip.getEndTime(), trip.getId(), trip.getServiceDate());
            } catch (Exception e) {
                log.warn("Could not check train availability before dispatch: {}", e.getMessage());
            }

            if (available) {
                Map<String, Object> dispatchFields = new LinkedHashMap<>();
                if (newlyAssigned) {
                    dispatchFields.put("assignedTrainId", trainId);
                    dispatchFields.put("assignedTrainName", trainName);
                    dispatchFields.put("assignmentStatus", "ASSIGNED");
                    dispatchFields.put("assignmentReason", "Auto-dispatched standby train " + trainName);
                }
                if (!tryClaimTripTransition(trip, originalStatus, TripStatus.ACTIVE, dispatchFields)) {
                    return;
                }
                if (newlyAssigned) {
                    trip.setAssignedTrainId(trainId);
                    trip.setAssignedTrainName(trainName);
                    trip.setAssignmentStatus("ASSIGNED");
                    trip.setAssignmentReason("Auto-dispatched standby train " + trainName);
                }

                boolean fleetUpdated = fleetClient.updateTrainStatus(trainId, "IN_SERVICE");
                if (!fleetUpdated) {
                    // Roll back ACTIVE claim to AWAITING_REPLACEMENT while preserving the selected train assignment
                    String abortReason = "Dispatch aborted: fleet-service failed to mark train " + trainId + " IN_SERVICE.";
                    tryClaimTripTransition(trip, TripStatus.ACTIVE, TripStatus.AWAITING_REPLACEMENT,
                            Map.of("changeReason", abortReason));
                    trip.setStatus(TripStatus.AWAITING_REPLACEMENT);
                    trip.setChangeReason(abortReason);
                    if (mongoTemplate == null) {
                        tripRepository.save(trip);
                    }
                    log.error("AUTO DISPATCH ABORTED: fleet-service status update failed for train {} on trip {}.",
                            trainId, trip.getTripCode());
                    return;
                }
                trip.setStatus(TripStatus.ACTIVE);
                if (mongoTemplate == null) {
                    tripRepository.save(trip);
                }
                log.info("AUTO DISPATCH: Trip {} dispatched on train {}.", trip.getTripCode(), trainId);
                return;
            }
        }

        if (!tryClaimTripTransition(trip, originalStatus, TripStatus.AWAITING_REPLACEMENT, null)) {
            return;
        }
        trip.setStatus(TripStatus.AWAITING_REPLACEMENT);
        if (mongoTemplate == null) {
            tripRepository.save(trip);
        }
        log.warn("Trip {} starting now without an available train; marked AWAITING_REPLACEMENT.", trip.getTripCode());
    }

    private void handleAutoComplete(ScheduleTrip trip) {
        TripStatus expected = trip.getStatus();
        if (!tryClaimTripTransition(trip, expected, TripStatus.COMPLETED, null)) {
            return;
        }
        String trainId = trip.getAssignedTrainId();
        trip.setStatus(TripStatus.COMPLETED);
        if (mongoTemplate == null) {
            tripRepository.save(trip);
        }

        if (trainId != null) {
            boolean updated = fleetClient.updateTrainStatus(trainId, "STANDBY");
            if (updated) {
                log.info("AUTO COMPLETE: Trip {} completed. Train {} returned to STANDBY.", trip.getTripCode(), trainId);
            } else {
                log.warn("AUTO COMPLETE: Trip {} marked COMPLETED, but failed to return train {} to STANDBY on fleet-service.",
                        trip.getTripCode(), trainId);
            }
        }
    }

    public WithdrawTrainResponse withdrawTrain(String trainId, boolean emergency) {
        if (!hasText(trainId)) {
            return new WithdrawTrainResponse(false, 0, 0);
        }

        List<ScheduleTrip> allTrips = tripRepository.findByServiceDateGreaterThanEqualAndStatusIn(
                TimeUtil.today(),
                List.of(TripStatus.PLANNED, TripStatus.ACTIVE, TripStatus.DELAYED, TripStatus.PROPOSED, TripStatus.AWAITING_REPLACEMENT)
        );

        List<ScheduleTrip> targetTrainTrips = allTrips.stream()
                .filter(t -> TrainIdUtil.matchesTrainIdentifier(t, trainId))
                .sorted(Comparator.comparing(ScheduleTrip::getServiceDate).thenComparingInt(ScheduleTrip::getStartMinutes))
                .collect(Collectors.toList());

        if (targetTrainTrips.isEmpty()) {
            boolean updated = fleetClient.updateTrainStatus(trainId, "IN_MAINTENANCE");
            if (!updated) {
                log.warn("No active/future trips for withdrawn train {}, and fleet-service status update failed.", trainId);
            }
            return new WithdrawTrainResponse(false, 0, 0);
        }

        boolean hadActiveTrip = targetTrainTrips.stream()
                .anyMatch(t -> t.getStatus() == TripStatus.ACTIVE || t.getStatus() == TripStatus.DELAYED);

        List<TrainAssetDto> standbyOrAvailable = null;
        try {
            standbyOrAvailable = fleetClient.getStandbyTrains();
            if (standbyOrAvailable == null || standbyOrAvailable.isEmpty()) {
                standbyOrAvailable = fleetClient.getAvailableTrains();
            }
        } catch (Exception e) {
            log.warn("Could not fetch standby/available trains during withdrawal: {}", e.getMessage());
        }
        if (standbyOrAvailable == null) {
            standbyOrAvailable = Collections.emptyList();
        }

        List<ScheduleTrip> tripsToSave = new ArrayList<>();
        Map<String, List<ScheduleTrip>> dayTripsCache = new HashMap<>();
        for (ScheduleTrip t : allTrips) {
            dayTripsCache.computeIfAbsent(t.getServiceDate(), k -> new ArrayList<>()).add(t);
        }

        if (emergency) {
            for (ScheduleTrip activeTrip : targetTrainTrips) {
                if (activeTrip.getStatus() == TripStatus.ACTIVE || activeTrip.getStatus() == TripStatus.DELAYED) {
                    activeTrip.setStatus(TripStatus.DISRUPTED);
                    activeTrip.setChangedBy("MAINTENANCE");
                    activeTrip.setChangedAt(Instant.now());
                    activeTrip.setChangeReason("Emergency withdrawal of train " + trainId
                            + "; trip interrupted. Control-room passenger handling is required.");
                    tripsToSave.add(activeTrip);
                }
            }
        } else if (hadActiveTrip) {
            log.info("Routine withdrawal for train {}: leaving in-progress ACTIVE/DELAYED trip(s) running to completion.",
                    trainId);
        }

        List<ScheduleTrip> futureTrips = targetTrainTrips.stream()
                .filter(t -> t.getStatus() != TripStatus.ACTIVE
                        && t.getStatus() != TripStatus.DELAYED
                        && t.getStatus() != TripStatus.CANCELLED)
                .collect(Collectors.toList());

        int futureTripsAffected = futureTrips.size();
        int futureTripsAwaitingReplacement = 0;
        Set<String> assignedReplacementTrainIds = new HashSet<>();

        for (ScheduleTrip trip : futureTrips) {
            String sDate = trip.getServiceDate();
            MaintenanceCheckResult maintResult = maintenanceClient.fetchActiveMaintenanceTrains(sDate);
            TrainAssetDto chosenReplacement = null;

            if (maintResult != null && maintResult.isAvailable()) {
                Set<String> activeMaint = maintResult.getActiveTrainIds();
                List<TrainAssetDto> candidates = standbyOrAvailable.stream()
                        .filter(tr -> tr != null && tr.getId() != null)
                        .filter(tr -> !TrainIdUtil.matchesTrainAssetIdentifier(tr, trainId))
                        .filter(tr -> !"IN_MAINTENANCE".equalsIgnoreCase(tr.getStatus()))
                        .filter(tr -> !TrainIdUtil.matchesMaintenanceSet(tr, activeMaint))
                        .sorted(Comparator.comparingLong(tr -> tr.getTotalMileageKm() != null ? tr.getTotalMileageKm().longValue() : 0L))
                        .collect(Collectors.toList());

                List<ScheduleTrip> dayTrips = dayTripsCache.getOrDefault(sDate, Collections.emptyList());
                for (TrainAssetDto candidate : candidates) {
                    if (isCandidateSafeForTrip(candidate, trip, dayTrips)) {
                        chosenReplacement = candidate;
                        break;
                    }
                }
            } else {
                log.warn("Maintenance service unavailable during replacement search for trip {} on {}; marking AWAITING_REPLACEMENT.",
                        trip.getTripCode(), sDate);
            }

            if (chosenReplacement != null) {
                String repName = hasText(chosenReplacement.getTrainNumber()) ? chosenReplacement.getTrainNumber() : chosenReplacement.getId();
                trip.setAssignedTrainId(chosenReplacement.getId());
                trip.setAssignedTrainName(repName);
                trip.setAssignmentStatus("ASSIGNED");
                trip.setAssignmentReason("Assigned replacement train " + repName + " after withdrawal of " + trainId);
                trip.setStatus(trip.getStatus() == TripStatus.PROPOSED ? TripStatus.PROPOSED : TripStatus.PLANNED);
                if (trip.getTripCode() != null && !trip.getTripCode().endsWith("-R")) {
                    trip.setTripCode(trip.getTripCode() + "-R");
                }
                trip.setChangedBy("MAINTENANCE");
                trip.setChangedAt(Instant.now());
                trip.setChangeReason("Re-assigned to train " + repName + " following withdrawal of " + trainId);

                assignedReplacementTrainIds.add(chosenReplacement.getId());
                tripsToSave.add(trip);
            } else {
                trip.setAssignedTrainId(null);
                trip.setAssignedTrainName("Train Not Assigned");
                trip.setAssignmentStatus("NOT_POSSIBLE");
                trip.setAssignmentReason("Train " + trainId + " withdrawn; no safe replacement train available.");
                trip.setStatus(TripStatus.AWAITING_REPLACEMENT);
                trip.setChangedBy("MAINTENANCE");
                trip.setChangedAt(Instant.now());
                trip.setChangeReason("Train " + trainId + " withdrawn; awaiting replacement.");
                futureTripsAwaitingReplacement++;
                tripsToSave.add(trip);
            }
        }

        if (!tripsToSave.isEmpty()) {
            tripRepository.saveAll(tripsToSave);
        }

        if (emergency || !hadActiveTrip) {
            boolean fleetUpdated = fleetClient.updateTrainStatus(trainId, "IN_MAINTENANCE");
            if (!fleetUpdated) {
                log.warn("Failed to set train {} status to IN_MAINTENANCE on fleet-service.", trainId);
            }
        }

        for (String repId : assignedReplacementTrainIds) {
            if (fleetClient.updateTrainStatus(repId, "IN_SERVICE")) {
                log.info("YARD REPLACEMENT: Train {} set to IN_SERVICE to cover withdrawn train {}.", repId, trainId);
            } else {
                log.warn("YARD REPLACEMENT: Failed to set replacement train {} to IN_SERVICE on fleet-service.", repId);
            }
        }

        return new WithdrawTrainResponse(hadActiveTrip, futureTripsAffected, futureTripsAwaitingReplacement);
    }

    private boolean isCandidateSafeForTrip(TrainAssetDto candidate, ScheduleTrip trip, List<ScheduleTrip> dayTrips) {
        if (TimeUtil.today().equals(trip.getServiceDate())) {
            boolean available = fleetClient.checkTrainAvailability(candidate.getId(), trip.getStartTime(), trip.getEndTime(), trip.getId(), trip.getServiceDate());
            if (!available) {
                return false;
            }
        }

        List<ScheduleTrip> safeDayTrips = dayTrips != null ? dayTrips : Collections.emptyList();
        List<ScheduleTrip> candidateDayTrips = safeDayTrips.stream()
                .filter(t -> !Objects.equals(t.getId(), trip.getId()))
                .filter(t -> TrainIdUtil.matchesTrainIdentifier(t, candidate.getId()))
                .filter(t -> t.getStatus() != TripStatus.CANCELLED && t.getStatus() != TripStatus.MISSED)
                .collect(Collectors.toList());

        StringBuilder reason = new StringBuilder();
        if (!safetyValidator.validateTrainTurnaroundAndOverlap(trip, candidateDayTrips, reason)
                || !safetyValidator.validateTrainDirectionContinuity(trip, candidateDayTrips, reason)
                || !safetyValidator.validateHeadways(trip, safeDayTrips, reason)
                || !safetyValidator.validateTrackOccupancy(trip, safeDayTrips, reason)) {
            return false;
        }

        String prevId = trip.getAssignedTrainId();
        String prevName = trip.getAssignedTrainName();
        trip.setAssignedTrainId(candidate.getId());
        trip.setAssignedTrainName(hasText(candidate.getTrainNumber()) ? candidate.getTrainNumber() : candidate.getId());
        try {
            return safetyValidator.validatePlatformOccupancy(trip, safeDayTrips, reason);
        } finally {
            trip.setAssignedTrainId(prevId);
            trip.setAssignedTrainName(prevName);
        }
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
