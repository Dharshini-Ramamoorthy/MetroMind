package com.kce.kmrl.schedule.service;

import com.kce.kmrl.schedule.client.ResilientFleetClient;
import com.kce.kmrl.schedule.client.ForecastClient;
import com.kce.kmrl.schedule.client.ResilientMaintenanceClient;
import com.kce.kmrl.schedule.client.ResilientMaintenanceClient.MaintenanceCheckResult;
import com.kce.kmrl.schedule.dto.ForecastScheduleResponse;
import com.kce.kmrl.schedule.dto.AdjustTripRequest;
import com.kce.kmrl.schedule.dto.ProposeTripRequest;
import com.kce.kmrl.schedule.dto.StatusUpdateRequest;
import com.kce.kmrl.schedule.dto.TrainAssetDto;
import com.kce.kmrl.schedule.dto.WithdrawTrainResponse;
import com.kce.kmrl.schedule.exception.DependentServiceUnavailableException;
import com.kce.kmrl.schedule.model.ScheduleTrip;
import com.kce.kmrl.schedule.model.TripStatus;
import com.kce.kmrl.schedule.repository.ScheduleTripRepository;
import com.kce.kmrl.schedule.util.TimeUtil;
import com.kce.kmrl.schedule.util.TrainIdUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.client.loadbalancer.LoadBalanced;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import com.kce.kmrl.schedule.model.ServiceDisruption;
import com.kce.kmrl.schedule.dto.TripDisruptionRequest;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class ScheduleService {

    private static final Logger log = LoggerFactory.getLogger(ScheduleService.class);

    private final ScheduleTripRepository tripRepository;
    private final DynamicScheduleEngine scheduleEngine;
    private final ResilientFleetClient fleetClient;
    private final ResilientMaintenanceClient maintenanceClient;
    private final RestClient loadBalancedRestClient;
    private final ForecastClient forecastClient;
    private final ServiceDayProfileResolver dayProfileResolver;

    @org.springframework.beans.factory.annotation.Autowired
    private ScheduleSafetyValidator safetyValidator;

    @org.springframework.beans.factory.annotation.Autowired
    private TrainAssignmentService trainAssignmentService;

    /**
     * Distributed lock service (MongoDB-backed, in-memory fallback).
     * Protects against concurrent schedule generation for the same date
     * across multiple service instances. Within a single instance the
     * per-date {@link java.util.concurrent.locks.ReentrantLock} inside
     * {@link ScheduleGenerationLockService} already serialises threads;
     * the MongoDB document extends that protection to multi-instance
     * deployments.
     *
     * NOTE: In-memory locks do NOT protect multiple service instances.
     * This MongoDB lock does, but it relies on a healthy MongoDB connection
     * and cannot guarantee strict mutual exclusion under network partition
     * or severe clock skew. For the current single-datacenter KMRL
     * deployment this is an acceptable and practical trade-off.
     */
    @org.springframework.beans.factory.annotation.Autowired
    private ScheduleGenerationLockService generationLockService;

    @org.springframework.beans.factory.annotation.Autowired
    private MongoTemplate mongoTemplate;

    private static final class DateLockEntry {
        final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
        int waiters = 0;
    }

    private final java.util.concurrent.locks.ReentrantLock scheduleLock = new java.util.concurrent.locks.ReentrantLock();
    private final Map<String, DateLockEntry> dateGenerationLocks = new HashMap<>();

    public static final String ROUTE_A = "Aluva to Thrippunithura";
    public static final String ROUTE_B = "Thrippunithura to Aluva";

    public static final int REAL_KMRL_PEAK_HEADWAY_SECONDS = 480;
    public static final int REAL_KMRL_OFFPEAK_HEADWAY_SECONDS = 720;
    public static final int REAL_KMRL_LATE_HEADWAY_SECONDS = 900;
    public static final int MIN_HEADWAY_SECONDS = 420;

    @Value("${schedule.default-weather:Clear}")
    private String defaultWeather;

    @Value("${internal.service-secret:}")
    private String internalServiceSecret;

    @Value("${schedule.fallback-peak-fleet:20}")
    private int fallbackPeakFleet = 20;

    @Value("${schedule.fallback-peak-slot-fleet:14}")
    private int fallbackPeakSlotFleet = 14;

    @Value("${schedule.fallback-offpeak-slot-fleet:8}")
    private int fallbackOffpeakSlotFleet = 8;

    @Value("${schedule.max-yard-reserve:3}")
    private int maxYardReserve = 3;

    @Value("${schedule.trip-duration-minutes:45}")
    private int tripDurationMinutes = 45;

    public ScheduleService(ScheduleTripRepository tripRepository,
                           DynamicScheduleEngine scheduleEngine,
                           ResilientFleetClient fleetClient,
                           ResilientMaintenanceClient maintenanceClient,
                           ForecastClient forecastClient,
                           ServiceDayProfileResolver dayProfileResolver,
                           @LoadBalanced RestClient.Builder restClientBuilder) {
        this.tripRepository = tripRepository;
        this.scheduleEngine = scheduleEngine;
        this.fleetClient = fleetClient;
        this.maintenanceClient = maintenanceClient;
        this.forecastClient = forecastClient;
        this.dayProfileResolver = dayProfileResolver;
        this.loadBalancedRestClient = restClientBuilder.build();
    }

    public List<ScheduleTrip> generateFullDayScheduleForDate(String serviceDate, String triggeredBy) {
        LocalDateTime requestedAt = TimeUtil.nowDateTime();
        long totalStart = System.currentTimeMillis();
        if (!hasText(serviceDate)) throw new IllegalArgumentException("serviceDate is required.");

        LocalDate date;
        try {
            date = LocalDate.parse(serviceDate);
        } catch (Exception ex) {
            throw new IllegalArgumentException("serviceDate must be yyyy-MM-dd.");
        }

        if (date.isBefore(TimeUtil.todayDate())) {
            throw new IllegalArgumentException("Cannot generate schedule for past date: " + serviceDate);
        }

        if (generationLockService == null) {
            throw new IllegalStateException("ScheduleGenerationLockService is required for schedule generation.");
        }

        DateLockEntry dateLockEntry;
        synchronized (dateGenerationLocks) {
            dateLockEntry = dateGenerationLocks.computeIfAbsent(serviceDate, k -> new DateLockEntry());
            dateLockEntry.waiters++;
        }
        dateLockEntry.lock.lock();
        String holderId = java.util.UUID.randomUUID().toString();
        boolean distributedAcquired = false;
        java.util.concurrent.atomic.AtomicBoolean lockLost = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.ScheduledExecutorService renewalExecutor = null;
        try {
            distributedAcquired = generationLockService.tryLock(serviceDate, holderId);
            if (!distributedAcquired) {
                throw new IllegalStateException(
                        "Schedule generation for " + serviceDate + " is already in progress on another instance.");
            }
            long renewIntervalSeconds = Math.max(10L, generationLockService.getLockTtlSeconds() / 3L);
            renewalExecutor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "schedule-lock-renew-" + serviceDate);
                thread.setDaemon(true);
                return thread;
            });
            renewalExecutor.scheduleAtFixedRate(() -> {
                if (!generationLockService.renewLock(serviceDate, holderId)) {
                    lockLost.set(true);
                    log.error("Lost distributed schedule generation lock for {} (holder={}).", serviceDate, holderId);
                }
            }, renewIntervalSeconds, renewIntervalSeconds, java.util.concurrent.TimeUnit.SECONDS);

            trainAssignmentService.clearCache();
            return generateFullDayScheduleLocked(serviceDate, date, triggeredBy, totalStart, lockLost, requestedAt);
        } finally {
            if (renewalExecutor != null) {
                renewalExecutor.shutdownNow();
            }
            trainAssignmentService.clearCache();
            if (distributedAcquired && !lockLost.get()) {
                generationLockService.unlock(serviceDate, holderId);
            }
            dateLockEntry.lock.unlock();
            synchronized (dateGenerationLocks) {
                dateLockEntry.waiters--;
                if (dateLockEntry.waiters == 0) {
                    dateGenerationLocks.remove(serviceDate, dateLockEntry);
                }
            }
        }
    }

    private List<ScheduleTrip> generateFullDayScheduleLocked(String serviceDate, LocalDate date,
                                                             String triggeredBy, long totalStart,
                                                             java.util.concurrent.atomic.AtomicBoolean lockLost,
                                                             LocalDateTime requestedAt) {
        boolean isToday = date.equals(TimeUtil.todayDate());
        int requestedMinute = requestedAt.getHour() * 60 + requestedAt.getMinute();
        if (requestedAt.getSecond() > 0 || requestedAt.getNano() > 0) {
            requestedMinute++;
        }
        int nowM = isToday ? requestedMinute : TimeUtil.SERVICE_START_MIN;

        List<ScheduleTrip> existing = tripRepository.findByServiceDate(serviceDate);
        List<ScheduleTrip> preservedTrips = new ArrayList<>();
        List<ScheduleTrip> preservedUpdated = new ArrayList<>();
        List<ScheduleTrip> obsoleteTrips = new ArrayList<>();
        List<ScheduleTrip> staleDrafts = new ArrayList<>();

        if (existing != null && !existing.isEmpty()) {
            for (ScheduleTrip existingTrip : existing) {
                if (existingTrip.getStatus() == TripStatus.DRAFT) {
                    staleDrafts.add(existingTrip);
                    continue;
                }
                boolean invalidFutureActive = isToday
                        && existingTrip.getStatus() == TripStatus.ACTIVE
                        && existingTrip.getStartMinutes() > nowM;
                if (isToday && !invalidFutureActive && (existingTrip.getStatus() == TripStatus.ACTIVE
                        || existingTrip.getStatus() == TripStatus.DELAYED
                        || existingTrip.getStatus() == TripStatus.COMPLETED
                        || existingTrip.getStatus() == TripStatus.DISRUPTED
                        || existingTrip.getStatus() == TripStatus.CANCELLED
                        || existingTrip.getStatus() == TripStatus.MISSED)) {
                    // Preserve actual operational outcomes; do not infer completion from the clock.
                    preservedTrips.add(existingTrip);
                } else {
                    obsoleteTrips.add(existingTrip);
                }
            }
            if (!obsoleteTrips.isEmpty()) {
                log.info("Regenerate {}: staged {} existing trips for replacement after draft validation (preserving {}).",
                        serviceDate, obsoleteTrips.size(), preservedTrips.size());
            }
        }

        if (tripDurationMinutes <= 0) {
            throw new IllegalStateException("schedule.trip-duration-minutes must be greater than zero.");
        }
        final int tripDuration = tripDurationMinutes;
        final int DAY_START = TimeUtil.SERVICE_START_MIN;
        final int DAY_END = TimeUtil.SERVICE_END_MIN;

        long t = System.currentTimeMillis();
        List<TrainAssetDto> candidatePool = buildVerifiedCandidatePool(serviceDate);
        log.info("FLEET TIME = {} ms ({} verified candidate trains)", System.currentTimeMillis() - t, candidatePool.size());

        candidatePool.sort(Comparator.comparingLong(train -> train.getTotalMileageKm() != null ? train.getTotalMileageKm().longValue() : 0L));

        ServiceDayProfileResolver.DayProfile dayProfile = dayProfileResolver.resolve(date);
        boolean holiday = dayProfile.dayType() == ServiceDayProfileResolver.DayType.PUBLIC_HOLIDAY;
        boolean festival = dayProfile.dayType() == ServiceDayProfileResolver.DayType.FESTIVAL;
        String weather = hasText(defaultWeather) ? defaultWeather : "Clear";

        t = System.currentTimeMillis();
        Map<Integer, ForecastScheduleResponse> forecastCache = forecastClient.getDailyProfile(date, holiday, festival, weather);
        if (forecastCache == null) {
            forecastCache = Collections.emptyMap();
        }

        int maxDemandFleet = forecastCache.values().stream()
                .filter(Objects::nonNull)
                .mapToInt(ForecastScheduleResponse::getRecommendedFleetSize)
                .max().orElse(0);
        boolean forecastFallbackActive = forecastCache.isEmpty() || forecastCache.values().stream()
                .filter(Objects::nonNull)
                .anyMatch(f -> f.isFallbackUsed() || "FALLBACK_HEURISTIC".equalsIgnoreCase(f.getDataSource()));
        if (forecastFallbackActive) {
            log.warn("[FORECAST FALLBACK] forecast-service XGBoost predictions unavailable for {} — schedule will use static heuristic fallback values.",
                    serviceDate);
        }
        log.info("FORECAST TIME = {} ms ({} 30-min slots, peak fleet={}, fallbackActive={})",
                System.currentTimeMillis() - t, forecastCache.size(), maxDemandFleet, forecastFallbackActive);

        int peakFleetCount = (maxDemandFleet > 0)
                ? Math.min(maxDemandFleet, candidatePool.size())
                : Math.min(fallbackPeakFleet, candidatePool.size());

        int surplusFleet = Math.max(0, candidatePool.size() - peakFleetCount);
        int reserveCount = Math.min(maxYardReserve, surplusFleet);

        List<TrainAssetDto> activePool = new ArrayList<>(candidatePool.subList(0, candidatePool.size() - reserveCount));
        if (activePool.isEmpty()) {
            throw new IllegalStateException("Not enough operational trains to generate a schedule: " + candidatePool.size() + " available");
        }
        List<TrainAssetDto> yardReserveFleet = candidatePool.subList(candidatePool.size() - reserveCount, candidatePool.size());

        Map<String, Integer> trainLastEnd      = new LinkedHashMap<>();
        Map<String, String>  trainNextRoute    = new HashMap<>();
        Map<String, Double>  trainAccumMileage = new HashMap<>();
        Map<String, Integer> trainParkedUntil  = new HashMap<>();
        Map<String, String>  trainParkedAt     = new HashMap<>();
        Set<String>          trainAtDepot      = new HashSet<>();

        final int ALUVA_POCKET_CAPACITY         = 2;
        final int THRIPPUNITHURA_POCKET_CAPACITY = 3;
        final int IDLE_TIMEOUT_MIN              = 60;

        for (TrainAssetDto train : activePool) {
            trainLastEnd.put(train.getId(), -1);
            trainNextRoute.put(train.getId(), "MUTTOM");
            trainAccumMileage.put(train.getId(), train.getTotalMileageKm() != null ? train.getTotalMileageKm().doubleValue() : 0.0);
        }

        for (ScheduleTrip preserved : preservedTrips) {
            String tid = preserved.getAssignedTrainId();
            if (hasText(tid) && !"Train Not Assigned".equals(tid)) {
                trainLastEnd.merge(tid, preserved.getEndMinutes(), Math::max);
                trainAccumMileage.merge(tid, 25.6, Double::sum);
                String route = preserved.getRouteName();
                trainNextRoute.put(tid, ROUTE_A.equals(route) || (route != null && route.contains("Aluva")) ? ROUTE_B : ROUTE_A);
            }
        }

        scheduleLock.lock();
        t = System.currentTimeMillis();
        try {
            List<ScheduleTrip> trips = new ArrayList<>(preservedTrips);
            Map<String, List<ScheduleTrip>> tripsByTrain = new HashMap<>();
            for (ScheduleTrip pt : preservedTrips) {
                if (pt.getAssignedTrainId() != null && !pt.getAssignedTrainId().equals("Train Not Assigned")) {
                    tripsByTrain.computeIfAbsent(pt.getAssignedTrainId(), k -> new ArrayList<>()).add(pt);
                }
            }
            int seq = preservedTrips.size() + 1;
            // Generate only future departures for today's service.
            double cursor = Math.max(DAY_START, isToday ? nowM : DAY_START);

            int lastDepartureMin = (festival || holiday) ? (23 * 60) : (22 * 60 + 30);
            while (cursor <= lastDepartureMin) {
                int startM = (int) Math.round(cursor);
                if (startM > lastDepartureMin) break;

                int slotHour = startM / 60;
                LocalTime slotTime = LocalTime.of(slotHour, startM % 60);

                int slotKey = (startM / 30) * 30;
                ForecastScheduleResponse forecast = forecastCache.getOrDefault(slotKey,
                        forecastCache.getOrDefault(slotKey - 30,
                        forecastCache.getOrDefault(slotKey + 30, null)));

                boolean isAiForecastAvailable = (forecast != null && forecast.getRecommendedHeadwaySeconds() > 0);
                boolean isPeakHour = isAiForecastAvailable
                        ? isPeakForecast(forecast)
                        : ((startM >= 7 * 60 && startM < 10 * 60 + 30) || (startM >= 17 * 60 && startM < 20 * 60));
                boolean isEarlyMorning = startM < 7 * 60;
                boolean isOffPeak = isAiForecastAvailable
                        ? !isPeakHour
                        : (!isPeakHour && (startM >= 10 * 60 + 30 && startM < 17 * 60));

                int baseHeadwaySec = isAiForecastAvailable
                        ? forecast.getRecommendedHeadwaySeconds()
                        : (isPeakHour ? REAL_KMRL_PEAK_HEADWAY_SECONDS
                          : isEarlyMorning ? REAL_KMRL_OFFPEAK_HEADWAY_SECONDS
                          : isOffPeak ? REAL_KMRL_OFFPEAK_HEADWAY_SECONDS
                          : REAL_KMRL_LATE_HEADWAY_SECONDS);

                int headwaySec = baseHeadwaySec;
                headwaySec = Math.max(MIN_HEADWAY_SECONDS, headwaySec);
                double headwayMin = headwaySec / 60.0;

                double dispatchIntervalMin = Math.max(3.5, headwayMin / 2.0);

                int forecastFleet = (forecast != null && forecast.getRecommendedFleetSize() > 0)
                        ? forecast.getRecommendedFleetSize() : 0;
                int slotFleetCeiling = (forecastFleet > 0)
                        ? Math.min(forecastFleet, activePool.size())
                        : (isPeakHour ? Math.min(fallbackPeakSlotFleet, activePool.size()) : Math.min(fallbackOffpeakSlotFleet, activePool.size()));

                int endM = startM + tripDuration;
                if (endM > 24 * 60) break;

                long concurrentNow = trips.stream()
                        .filter(tr -> tr.getStartMinutes() < endM && tr.getEndMinutes() > startM)
                        .count();

                if (concurrentNow >= slotFleetCeiling) {
                    log.info("SLOT CAPACITY SKIP {}:{} demandFleet={} concurrentTrips={} dispatchInterval={}min",
                            startM / 60, String.format("%02d", startM % 60),
                            forecastFleet, concurrentNow, String.format("%.2f", dispatchIntervalMin));
                    cursor += dispatchIntervalMin;
                    continue;
                }

                for (String tid : new ArrayList<>(trainNextRoute.keySet())) {
                    if (trainAtDepot.contains(tid)) continue;
                    if (trainParkedUntil.containsKey(tid)) continue;
                    int lastEnd = trainLastEnd.getOrDefault(tid, -1);
                    if (lastEnd < 0) continue;
                    int idleMinutes = startM - lastEnd;
                    if (idleMinutes > IDLE_TIMEOUT_MIN) {
                        trainAtDepot.add(tid);

                        trainParkedAt.remove(tid);
                        trainParkedUntil.remove(tid);
                        log.debug("Train {} idle {}min at terminal — returning to Muttom depot.", tid, idleMinutes);
                    }
                }

                if (isPeakHour && !trainAtDepot.isEmpty()) {
                    long neededMore = slotFleetCeiling - concurrentNow;
                    if (neededMore > 0) {
                        List<String> depotByMileage = trainAtDepot.stream()
                                .sorted(Comparator.comparingDouble(tid ->
                                        trainAccumMileage.getOrDefault(tid, 0.0)))
                                .collect(Collectors.toList());
                        for (String tid : depotByMileage) {
                            if (neededMore <= 0) break;
                            trainAtDepot.remove(tid);

                            trainLastEnd.put(tid, startM);
                            neededMore--;
                            log.debug("Train {} re-deployed from Muttom depot for peak demand at {}:{}",
                                    tid, startM / 60, String.format("%02d", startM % 60));
                        }
                    }
                }

                if (isOffPeak) {

                    long activeRunning = trainNextRoute.keySet().stream()
                            .filter(tid -> !trainParkedUntil.containsKey(tid))
                            .filter(tid -> !trainAtDepot.contains(tid))
                            .filter(tid -> trainLastEnd.getOrDefault(tid, -1) >= 0)
                            .count();

                    if (activeRunning > slotFleetCeiling) {

                        List<String> parkCandidates = trainNextRoute.keySet().stream()
                                .filter(tid -> !trainParkedUntil.containsKey(tid))
                                .filter(tid -> !trainAtDepot.contains(tid))
                                .filter(tid -> trainLastEnd.getOrDefault(tid, -1) >= 0)
                                .filter(tid -> trainLastEnd.getOrDefault(tid, -1) <= startM)
                                .sorted(Comparator.comparingDouble((String tid) ->
                                        trainAccumMileage.getOrDefault(tid, 0.0)).reversed())
                                .collect(Collectors.toList());

                        for (String tid : parkCandidates) {
                            if (activeRunning <= slotFleetCeiling) break;
                            String lastRoute = trainNextRoute.getOrDefault(tid, "MUTTOM");
                            String parkAt    = ROUTE_B.equals(lastRoute) ? "ALUVA" : "THRIPPUNITHURA";
                            long aluvaParked = trainParkedAt.values().stream().filter("ALUVA"::equals).count();
                            long tptParked   = trainParkedAt.values().stream().filter("THRIPPUNITHURA"::equals).count();

                            if ("ALUVA".equals(parkAt) && aluvaParked < ALUVA_POCKET_CAPACITY) {
                                trainParkedAt.put(tid, "ALUVA");
                                int nextPeakMinute = forecastCache.entrySet().stream()
                                        .filter(entry -> entry.getKey() > startM && entry.getValue() != null)
                                        .filter(entry -> isPeakForecast(entry.getValue()))
                                        .mapToInt(Map.Entry::getKey)
                                        .min()
                                        .orElse(DAY_END);
                                trainParkedUntil.put(tid, nextPeakMinute);
                                activeRunning--;
                                log.debug("Train {} (high mileage {}) parked in Aluva pocket until the next forecast peak", tid,
                                        String.format("%.0f", trainAccumMileage.getOrDefault(tid, 0.0)));
                            } else if ("THRIPPUNITHURA".equals(parkAt) && tptParked < THRIPPUNITHURA_POCKET_CAPACITY) {
                                trainParkedAt.put(tid, "THRIPPUNITHURA");
                                int nextPeakMinute = forecastCache.entrySet().stream()
                                        .filter(entry -> entry.getKey() > startM && entry.getValue() != null)
                                        .filter(entry -> isPeakForecast(entry.getValue()))
                                        .mapToInt(Map.Entry::getKey)
                                        .min()
                                        .orElse(DAY_END);
                                trainParkedUntil.put(tid, nextPeakMinute);
                                activeRunning--;
                                log.debug("Train {} (high mileage {}) parked in Thrippunithura pocket until the next forecast peak", tid,
                                        String.format("%.0f", trainAccumMileage.getOrDefault(tid, 0.0)));
                            }
                        }
                    }
                }

                if (!isOffPeak) {
                    for (String tid : new ArrayList<>(trainParkedUntil.keySet())) {
                        if (startM >= trainParkedUntil.get(tid)) {
                            trainParkedUntil.remove(tid);
                            trainParkedAt.remove(tid);
                            trainLastEnd.put(tid, startM);
                            log.debug("Train {} un-parked from pocket — peak demand resumed at {}:{}",
                                    tid, startM / 60, String.format("%02d", startM % 60));
                        }
                    }
                }

                List<TrainAssetDto> eligiblePool;
                if (isOffPeak) {
                    eligiblePool = activePool.stream()
                            .filter(tr -> !trainParkedUntil.containsKey(tr.getId()))
                            .filter(tr -> !trainAtDepot.contains(tr.getId()))
                            // Include unused standby trains; the assignment service validates whether each can safely take this trip.
                            .collect(Collectors.toList());

                    if (eligiblePool.isEmpty()) {
                        eligiblePool = activePool.stream()
                                .filter(tr -> !trainParkedUntil.containsKey(tr.getId()))
                                .filter(tr -> !trainAtDepot.contains(tr.getId()))
                                .collect(Collectors.toList());
                    }
                } else {

                    eligiblePool = activePool.stream()
                            .filter(tr -> !trainParkedUntil.containsKey(tr.getId()))
                            .filter(tr -> !trainAtDepot.contains(tr.getId()))
                            .collect(Collectors.toList());
                }

                String preferredRoute = (seq % 2 != 0) ? ROUTE_A : ROUTE_B;
                String otherRoute     = preferredRoute.equals(ROUTE_A) ? ROUTE_B : ROUTE_A;
                String routeName      = preferredRoute;
                String tripCode       = "RUN-AI-" + String.format("%03d", seq);
                String tripId         = "TR-" + serviceDate + "-AI-" + String.format("%03d", seq) + "-" + UUID.randomUUID().toString().substring(0, 6);

                ScheduleTrip trip = new ScheduleTrip();
                trip.setId(tripId); trip.setTripCode(tripCode);
                trip.setRouteName(routeName);
                trip.setStartMinutes(startM); trip.setEndMinutes(endM);
                trip.setStartTime(TimeUtil.formatMinutesToTime(startM));
                trip.setEndTime(TimeUtil.formatMinutesToTime(endM));
                trip.setServiceDate(serviceDate);
                trip.setSource(forecastFallbackActive ? "FALLBACK_HEURISTIC" : "AI_FORECAST");
                trip.setChangedBy(hasText(triggeredBy) ? triggeredBy : "SADA");
                trip.setChangedAt(Instant.now());
                if (forecastFallbackActive) {
                    trip.setChangeReason("Generated using static heuristic fallback (XGBoost forecast-service unavailable)");
                }
                if (forecast != null) {
                    trip.setPeakStation(forecast.getPeakStation());
                    trip.setPeakDemand(forecast.getPeakDemand());
                    trip.setPredictedSurgeMultiplier(forecast.getPredictedSurgeMultiplier());
                    trip.setEstimatedCapacityPct(forecast.getEstimatedCapacityPct());
                }

                StringBuilder assignmentReason = new StringBuilder();
                TrainAssetDto bestTrain = trainAssignmentService.findSafeTrain(trip, trips, tripsByTrain, eligiblePool, assignmentReason, isPeakHour);

                if (bestTrain == null) {
                    trip.setRouteName(otherRoute);
                    StringBuilder altReason = new StringBuilder();
                    TrainAssetDto altTrain = trainAssignmentService.findSafeTrain(trip, trips, tripsByTrain, eligiblePool, altReason, isPeakHour);
                    if (altTrain != null) {
                        bestTrain = altTrain;
                        assignmentReason = altReason;
                        routeName = otherRoute;
                    } else {
                        trip.setRouteName(preferredRoute);
                    }
                }

                if (bestTrain == null) {

                    int[] minuteOffsets = {-1, 1, -2, 2};
                    for (int offsetMinutes : minuteOffsets) {
                        int tempStart = startM + offsetMinutes;
                        int tempEnd   = endM   + offsetMinutes;
                        if (tempStart < DAY_START || tempEnd > 24 * 60 || tempStart == startM || (isToday && tempStart < nowM)) continue;

                        ScheduleTrip tempTrip = new ScheduleTrip();
                        tempTrip.setId(tripId); tempTrip.setTripCode(tripCode);
                        tempTrip.setRouteName(routeName);
                        tempTrip.setStartMinutes(tempStart); tempTrip.setEndMinutes(tempEnd);
                        tempTrip.setStartTime(TimeUtil.formatMinutesToTime(tempStart));
                        tempTrip.setEndTime(TimeUtil.formatMinutesToTime(tempEnd));
                        tempTrip.setServiceDate(serviceDate);

                        if (safetyValidator.validateHeadways(tempTrip, trips, null) &&
                            safetyValidator.validateTrackOccupancy(tempTrip, trips, null)) {
                            StringBuilder shiftReason = new StringBuilder();
                            TrainAssetDto shifted = trainAssignmentService.findSafeTrain(tempTrip, trips, tripsByTrain, eligiblePool, shiftReason, isPeakHour);
                            if (shifted != null) {
                                trip.setStartMinutes(tempStart); trip.setEndMinutes(tempEnd);
                                trip.setStartTime(tempTrip.getStartTime()); trip.setEndTime(tempTrip.getEndTime());
                                bestTrain = shifted; assignmentReason = shiftReason;
                                log.info("Shifted trip {} by {} min to resolve conflict. New start: {}", tripCode, offsetMinutes, trip.getStartTime());
                                break;
                            }
                        }
                    }
                }

                if (bestTrain == null) {
                    log.info("TRAIN ASSIGNMENT SKIP {}:{} (concurrent={}, ceiling={}, eligibleTrains={}, forecastFleet={})",
                            startM / 60, String.format("%02d", startM % 60),
                            concurrentNow, slotFleetCeiling, eligiblePool.size(), forecastFleet);

                    if (startM >= 21 * 60) break;

                    cursor += dispatchIntervalMin;
                    seq++;
                    continue;
                }

                trip.setAssignedTrainId(bestTrain.getId());
                trip.setAssignedTrainName(bestTrain.getTrainNumber() != null ? bestTrain.getTrainNumber() : bestTrain.getId());
                trip.setAssignmentStatus("ASSIGNED");
                trip.setAssignmentReason(assignmentReason.toString());
                trip.setOccupancyStart(trip.getStartMinutes());
                trip.setOccupancyEnd(trip.getEndMinutes());

                if (routeName.contains("Aluva to Thrippunithura")) {
                    trip.setTrackId("T1");
                    trip.setSectionIds("ALU_EDP_UP,EDP_JLN_UP,JLN_MGR_UP,MGR_TPT_UP");
                    trip.setPlatformId("ALU_P" + ((seq % 2) + 1));
                } else {
                    trip.setTrackId("T2");
                    trip.setSectionIds("TPT_MGR_DN,MGR_JLN_DN,JLN_EDP_DN,EDP_ALU_DN");
                    trip.setPlatformId("TPT_P" + ((seq % 3) + 1));
                }

                trainLastEnd.put(bestTrain.getId(), trip.getEndMinutes());
                trainAccumMileage.merge(bestTrain.getId(), 25.6, Double::sum);
                trainNextRoute.put(bestTrain.getId(), ROUTE_A.equals(routeName) ? ROUTE_B : ROUTE_A);

                // Only SADA approval and dispatch can advance this trip's lifecycle.
                trip.setStatus(TripStatus.PROPOSED);
                trips.add(trip);
                tripsByTrain.computeIfAbsent(bestTrain.getId(), k -> new ArrayList<>()).add(trip);

                cursor = Math.max(cursor + dispatchIntervalMin, startM + dispatchIntervalMin);
                seq++;
            }

            log.info("SCHEDULING LOOP TIME = {} ms", System.currentTimeMillis() - t);

            Set<String> preservedIds = preservedTrips.stream()
                    .map(ScheduleTrip::getId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet());

            List<ScheduleTrip> newTrips = trips.stream()
                    .filter(tr -> !preservedIds.contains(tr.getId()))
                    .filter(tr -> "ASSIGNED".equals(tr.getAssignmentStatus()))
                    .collect(Collectors.toList());

            validateGeneratedSchedule(newTrips, preservedTrips, serviceDate);

            if (lockLost.get()) {
                throw new IllegalStateException(
                        "Lost distributed schedule generation lock for " + serviceDate + "; aborting before persisting.");
            }

            // Draft-and-activate: stage new trips as DRAFT first, activate them, and only
            // retire obsolete trips after activation succeeds so existing schedules are never lost.
            t = System.currentTimeMillis();
            Map<String, TripStatus> targetStatuses = new LinkedHashMap<>();
            for (ScheduleTrip nt : newTrips) {
                targetStatuses.put(nt.getId(), nt.getStatus() != null ? nt.getStatus() : TripStatus.PROPOSED);
                nt.setStatus(TripStatus.DRAFT);
            }

            if (!newTrips.isEmpty()) {
                try {
                    tripRepository.saveAll(newTrips);

                    for (ScheduleTrip nt : newTrips) {
                        nt.setStatus(targetStatuses.get(nt.getId()));
                    }
                    List<ScheduleTrip> toActivate = new ArrayList<>(newTrips);
                    toActivate.addAll(preservedUpdated);
                    tripRepository.saveAll(toActivate);
                } catch (Exception ex) {
                    log.error("Failed during draft-and-activate for {}: {}. Rolling back draft trips; existing schedule preserved.",
                            serviceDate, ex.getMessage(), ex);
                    try {
                        tripRepository.deleteAll(newTrips);
                    } catch (Exception rollbackEx) {
                        log.error("Failed to clean up draft trips for {} after activation error: {}",
                                serviceDate, rollbackEx.getMessage(), rollbackEx);
                    }
                    throw ex;
                }
            } else if (!preservedUpdated.isEmpty()) {
                tripRepository.saveAll(preservedUpdated);
            }

            List<ScheduleTrip> toDelete = new ArrayList<>(obsoleteTrips);
            toDelete.addAll(staleDrafts);
            if (!toDelete.isEmpty()) {
                tripRepository.deleteAll(toDelete);
                log.info("Retired {} obsolete/stale trips for {} after activating {} new trips.",
                        toDelete.size(), serviceDate, newTrips.size());
            }
            log.info("DB SAVE TIME = {} ms ({} new, {} preserved)", System.currentTimeMillis() - t, newTrips.size(), preservedTrips.size());

            // Fleet state is changed by dispatch and withdrawal, not by schedule generation.

            log.info("Generated {} NEW future PROPOSED trips for {} (peak-fleet={}, yard-reserve={}, historical/operational trips preserved={}).",
                    newTrips.size(), serviceDate, peakFleetCount, reserveCount, preservedTrips.size());

            t = System.currentTimeMillis();
            // Approval task counts only this generation batch, never preserved history.
            pushBatchApprovalTask(serviceDate, newTrips.size(), triggeredBy, forecastFallbackActive);
            log.info("APPROVER TIME = {} ms", System.currentTimeMillis() - t);

            log.info("TOTAL GENERATION TIME = {} ms", System.currentTimeMillis() - totalStart);
            // Return only newly generated proposals. Preserved COMPLETED/ACTIVE/etc.
            // records remain stored as history but are not reported as newly generated.
            return newTrips;
        } finally {
            scheduleLock.unlock();
        }
    }


    public ServiceDisruption reportTripDisruption(String tripId, TripDisruptionRequest request, String actor) {
        if (request == null || !hasText(request.getReason()) || !hasText(request.getLastKnownStation())) {
            throw new IllegalArgumentException("reason and lastKnownStation are required.");
        }
        if (request.getEstimatedAffectedPassengers() != null && request.getEstimatedAffectedPassengers() < 0) {
            throw new IllegalArgumentException("estimatedAffectedPassengers cannot be negative.");
        }
        ScheduleTrip trip = tripRepository.findById(tripId)
                .orElseThrow(() -> new IllegalArgumentException("Trip not found: " + tripId));
        if (trip.getStatus() != TripStatus.ACTIVE && trip.getStatus() != TripStatus.DELAYED) {
            throw new IllegalStateException("Only an ACTIVE or DELAYED trip can be reported as an in-progress disruption.");
        }
        if (!hasText(trip.getAssignedTrainId())) {
            throw new IllegalStateException("The disrupted trip has no assigned train.");
        }
        scheduleEngine.withdrawTrain(trip.getAssignedTrainId(), true);
        ScheduleTrip updatedTrip = tripRepository.findById(tripId).orElse(trip);
        if (updatedTrip.getStatus() != TripStatus.DISRUPTED) {
            throw new IllegalStateException("Could not mark the active trip DISRUPTED; verify fleet withdrawal before retrying.");
        }
        ServiceDisruption disruption = new ServiceDisruption();
        disruption.setId(UUID.randomUUID().toString());
        disruption.setTripId(tripId);
        disruption.setTrainId(trip.getAssignedTrainId());
        disruption.setReason(request.getReason().trim());
        disruption.setSeverity(hasText(request.getSeverity()) ? request.getSeverity().trim().toUpperCase(Locale.ROOT) : "UNSPECIFIED");
        disruption.setLastKnownStation(request.getLastKnownStation().trim());
        disruption.setEstimatedAffectedPassengers(request.getEstimatedAffectedPassengers());
        disruption.setStatus("OPEN");
        disruption.setPassengerHandlingStatus("PENDING_CONTROL_ROOM_ACTION");
        disruption.setOperationalNotes(request.getOperationalNotes());
        disruption.setReportedBy(hasText(actor) ? actor : "unknown");
        disruption.setReportedAt(Instant.now());
        return mongoTemplate.save(disruption);
    }

    public List<ServiceDisruption> getTripDisruptions(String tripId) {
        return mongoTemplate.find(Query.query(Criteria.where("tripId").is(tripId)), ServiceDisruption.class);
    }

    public ServiceDisruption updateDisruptionHandling(String disruptionId, String status, String notes, String actor) {
        if (!hasText(status)) throw new IllegalArgumentException("Passenger-handling status is required.");
        Set<String> allowed = Set.of("PENDING_CONTROL_ROOM_ACTION", "PASSENGERS_ALIGHTED",
                "PASSENGERS_TRANSFERRED", "ALTERNATIVE_SERVICE_ARRANGED", "RESOLVED");
        String normalized = status.trim().toUpperCase(Locale.ROOT);
        if (!allowed.contains(normalized)) throw new IllegalArgumentException("Unsupported passenger-handling status: " + status);
        ServiceDisruption disruption = mongoTemplate.findById(disruptionId, ServiceDisruption.class);
        if (disruption == null) throw new IllegalArgumentException("Disruption not found: " + disruptionId);
        disruption.setPassengerHandlingStatus(normalized);
        disruption.setStatus("RESOLVED".equals(normalized) ? "CLOSED" : "OPEN");
        if (notes != null) disruption.setOperationalNotes(notes);
        disruption.setUpdatedBy(hasText(actor) ? actor : "unknown");
        disruption.setUpdatedAt(Instant.now());
        return mongoTemplate.save(disruption);
    }

    private boolean isPeakForecast(ForecastScheduleResponse forecast) {
        if (forecast == null) {
            return false;
        }
        if (forecast.getIsPeak() != null) {
            return forecast.getIsPeak();
        }
        return forecast.getPredictedSurgeMultiplier() >= 1.2
                || forecast.getEstimatedCapacityPct() >= 85;
    }

    private void validateGeneratedSchedule(List<ScheduleTrip> newTrips, List<ScheduleTrip> preservedTrips, String serviceDate) {
        if (newTrips.isEmpty() && preservedTrips.isEmpty()) {
            throw new IllegalStateException("Schedule generation produced zero valid trips for " + serviceDate + "; existing schedule preserved.");
        }
        List<ScheduleTrip> assembled = new ArrayList<>(preservedTrips);
        for (ScheduleTrip trip : newTrips) {
            if (!hasText(trip.getAssignedTrainId()) || !"ASSIGNED".equals(trip.getAssignmentStatus())) {
                throw new IllegalStateException("Generated trip " + trip.getTripCode() + " is missing a valid train assignment.");
            }
            if (trip.getEndMinutes() <= trip.getStartMinutes()) {
                throw new IllegalStateException("Generated trip " + trip.getTripCode() + " has invalid time window.");
            }
            StringBuilder reason = new StringBuilder();
            if (!safetyValidator.validateHeadways(trip, assembled, reason)) {
                throw new IllegalStateException("Generated trip " + trip.getTripCode() + " failed headway validation: " + reason);
            }
            if (!safetyValidator.validateTrackOccupancy(trip, assembled, reason)) {
                throw new IllegalStateException("Generated trip " + trip.getTripCode() + " failed track occupancy validation: " + reason);
            }
            assembled.add(trip);
        }
    }

    private void pushBatchApprovalTask(String serviceDate, int tripCount, String triggeredBy, boolean forecastFallbackActive) {
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("targetEntityId", serviceDate);
            payload.put("requestType", "SCHEDULE_PROPOSAL");
            String titlePrefix = forecastFallbackActive
                    ? "Schedule Proposal [FALLBACK HEURISTIC] — "
                    : "AI Schedule Proposal — ";
            String descSuffix = forecastFallbackActive
                    ? " [WARNING: forecast-service unavailable; generated with static heuristic fallback]"
                    : "";
            payload.put("title", titlePrefix + serviceDate);
            payload.put("description", "Generated full-day schedule for " + serviceDate + ": " + tripCount + " trips proposed (05:00 – 23:00)." + descSuffix);
            payload.put("priority", "HIGH");
            payload.put("requestedBy", triggeredBy != null ? triggeredBy : "AI_CRON");

            var requestSpec = loadBalancedRestClient.post()
                    .uri("http://approver-service/api/approver/tasks/submit")
                    .header("X-User-Id", hasText(triggeredBy) ? triggeredBy : "schedule-service")
                    .header("X-User-Role", hasText(triggeredBy) && !"AI_CRON".equalsIgnoreCase(triggeredBy) ? "OC" : "SYSTEM");
            if (internalServiceSecret != null && !internalServiceSecret.isBlank()) {
                requestSpec.header("X-Gateway-Secret", internalServiceSecret);
            }
            requestSpec.body(payload)
                    .retrieve()
                    .toBodilessEntity();

            log.info("Pushed batch SCHEDULE_PROPOSAL approval task for {} ({} trips).", serviceDate, tripCount);
        } catch (Exception e) {
            log.error("Failed to push batch approval task to approver-service: {}", e.getMessage());
        }
    }

    private void pushSingleTripApprovalTask(ScheduleTrip trip, String triggeredBy, String requesterUserId, String requesterRole) {
        try {
            Map<String, Object> payload = new HashMap<>();
            payload.put("targetEntityId", trip.getId());
            payload.put("requestType", "SCHEDULE_PROPOSAL");
            payload.put("title", "Trip Proposal — " + trip.getTripCode() + " (" + trip.getServiceDate() + ")");
            payload.put("description", "OC proposed " + trip.getTripCode() + " on " + trip.getRouteName() + " (" + trip.getStartTime() + " – " + trip.getEndTime() + ") with train " + trip.getAssignedTrainName() + " [" + trip.getAssignedTrainId() + "].");
            payload.put("priority", "HIGH");
            payload.put("requestedBy", hasText(triggeredBy) ? triggeredBy : "OC");

            var requestSpec = loadBalancedRestClient.post()
                    .uri("http://approver-service/api/approver/tasks/submit")
                    .header("X-User-Id", hasText(requesterUserId) ? requesterUserId : "schedule-service")
                    .header("X-User-Role", hasText(requesterRole) ? requesterRole : "OC");
            if (internalServiceSecret != null && !internalServiceSecret.isBlank()) {
                requestSpec.header("X-Gateway-Secret", internalServiceSecret);
            }
            requestSpec.body(payload)
                    .retrieve()
                    .toBodilessEntity();

            log.info("Pushed single SCHEDULE_PROPOSAL approval task for trip {}", trip.getId());
        } catch (Exception e) {
            log.error("Failed to push single trip approval task to approver-service: {}", e.getMessage());
        }
    }

    public List<ScheduleTrip> getTripsByDate(String serviceDate) {
        List<ScheduleTrip> list = tripRepository.findByServiceDate(serviceDate);
        if (list == null || list.isEmpty()) return new ArrayList<>();
        return list.stream()
                .filter(t -> t.getStatus() != TripStatus.DRAFT)
                .collect(Collectors.toList());
    }

    public List<ScheduleTrip> getTripsInCurrentTimeWindow() {
        return getTripsByDate(TimeUtil.today());
    }

    public List<ScheduleTrip> getTripsForDate(String date) {
        return getTripsByDate(date);
    }

    public List<ScheduleTrip> saveTrips(List<ScheduleTrip> trips) {
        return tripRepository.saveAll(trips);
    }

    public ScheduleTrip getTripById(String tripId) {
        return tripRepository.findById(tripId)
                .orElseThrow(() -> new IllegalArgumentException("Trip schedule not found: " + tripId));
    }

    public WithdrawTrainResponse withdrawTrain(String trainId, boolean emergency) {
        return scheduleEngine.withdrawTrain(trainId, emergency);
    }

    public ScheduleTrip proposeTrip(ProposeTripRequest request) {
        return proposeTrip(request, "OC", "OC");
    }

    public ScheduleTrip proposeTrip(ProposeTripRequest request, String callerRole) {
        return proposeTrip(request, callerRole, "OC");
    }

    public ScheduleTrip proposeTrip(ProposeTripRequest request, String callerRole, String callerUserId) {
        scheduleLock.lock();
        try {
            trainAssignmentService.clearCache();
            if (request == null || !hasText(request.getServiceDate())) {
                throw new IllegalArgumentException("serviceDate cannot be null or blank");
            }
            if (!hasText(request.getTripCode())) {
                throw new IllegalArgumentException("tripCode cannot be null or blank");
            }

            String serviceDate = request.getServiceDate().trim();
            LocalDate requestedServiceDate;
            try {
                requestedServiceDate = LocalDate.parse(serviceDate);
            } catch (Exception ex) {
                throw new IllegalArgumentException("serviceDate must be yyyy-MM-dd.");
            }
            if (requestedServiceDate.isBefore(TimeUtil.todayDate())) {
                throw new IllegalArgumentException("serviceDate cannot be in the past");
            }

            String cleanRole = hasText(callerRole) ? callerRole.trim().toUpperCase(Locale.ENGLISH).replace("ROLE_", "") : "OC";
            boolean isSystemCaller = "SYSTEM".equals(cleanRole);
            if (!hasText(request.getAssignedTrainId()) && !isSystemCaller) {
                throw new IllegalArgumentException("Cannot schedule trip: A specific Train Set ID must be provided.");
            }

            int fallbackStartMinutes = TimeUtil.nowMinutes();
            String rawStartTime = hasText(request.getStartTime()) ? request.getStartTime() : TimeUtil.formatMinutesToTime(fallbackStartMinutes);
            int startMinutes = parseTimeToMinutes(rawStartTime, fallbackStartMinutes);
            int fallbackEndMinutes = startMinutes + 45;
            String rawEndTime = hasText(request.getEndTime()) ? request.getEndTime() : TimeUtil.formatMinutesToTime(fallbackEndMinutes);
            int endMinutes = parseTimeToMinutes(rawEndTime, fallbackEndMinutes);
            String startTime = TimeUtil.formatMinutesToTime(startMinutes);
            String endTime = TimeUtil.formatMinutesToTime(endMinutes);

            if (endMinutes - startMinutes > 60) {
                throw new IllegalArgumentException("Cannot schedule trip: Maximum allowable trip duration is 60 minutes. Proposed duration: " + (endMinutes - startMinutes) + " minutes.");
            }
            if (endMinutes <= startMinutes) {
                throw new IllegalArgumentException("Cannot schedule trip: End time must be strictly after start time.");
            }
            if (startMinutes < TimeUtil.SERVICE_START_MIN || endMinutes > TimeUtil.SERVICE_END_MIN) {
                throw new IllegalArgumentException("Cannot schedule trip: Time falls outside of operating hours (05:00 - 23:00).");
            }

            String routeName = hasText(request.getRouteName()) ? request.getRouteName().trim() : ROUTE_A;

            List<ScheduleTrip> dayTrips = tripRepository.findByServiceDate(serviceDate);
            String requestedTripCode = request.getTripCode().trim();
            Optional<ScheduleTrip> existingProposal = dayTrips.stream()
                    .filter(existing -> existing.getTripCode() != null
                            && existing.getTripCode().equalsIgnoreCase(requestedTripCode))
                    .findFirst();
            if (existingProposal.isPresent()) {
                ScheduleTrip existing = existingProposal.get();
                boolean sameProposal = Objects.equals(existing.getRouteName(), routeName)
                        && Objects.equals(existing.getStartMinutes(), startMinutes)
                        && Objects.equals(existing.getEndMinutes(), endMinutes);
                if (sameProposal) {
                    log.info("Returning existing proposal {} for duplicate submission of trip code {} on {}.",
                            existing.getId(), requestedTripCode, serviceDate);
                    return existing;
                }
                throw new IllegalArgumentException(
                        "Trip code " + requestedTripCode + " already exists for service date " + serviceDate
                                + " with different trip details. Reconcile the existing proposal before resubmitting.");
            }

            List<TrainAssetDto> candidatePool = buildVerifiedCandidatePool(serviceDate);

            String id = "TR-" + serviceDate + "-" + requestedTripCode + "-" + UUID.randomUUID().toString().substring(0, 8);
            ScheduleTrip trip = new ScheduleTrip();
            trip.setId(id);
            trip.setTripCode(request.getTripCode().trim());
            trip.setRouteName(routeName);
            trip.setStartTime(startTime);
            trip.setEndTime(endTime);
            trip.setStartMinutes(startMinutes);
            trip.setEndMinutes(endMinutes);
            trip.setServiceDate(serviceDate);
            trip.setSource(hasText(request.getSource()) ? request.getSource().trim().toUpperCase(Locale.ENGLISH) : (isSystemCaller ? "AI_FORECAST" : "MANUAL"));
            trip.setChangedBy(isSystemCaller ? "SYSTEM" : "MANUAL");
            trip.setChangedAt(Instant.now());

            StringBuilder timingRejectReason = new StringBuilder();
            boolean timingSafe = safetyValidator.validateHeadways(trip, dayTrips, timingRejectReason) &&
                                 safetyValidator.validateTrackOccupancy(trip, dayTrips, timingRejectReason);
            if (!timingSafe) {
                throw new IllegalArgumentException("Cannot schedule trip: " + timingRejectReason.toString());
            }

            final TrainAssetDto requestedTrain;
            if (hasText(request.getAssignedTrainId())) {
                String targetTrainId = normalizeTrainId(request.getAssignedTrainId());
                TrainAssetDto foundTrain = candidatePool.stream()
                        .filter(t -> t.getId().equalsIgnoreCase(targetTrainId))
                        .findFirst()
                        .orElse(null);

                if (foundTrain == null) {
                    throw new IllegalArgumentException("Cannot schedule trip: Requested train " + targetTrainId + " is unavailable, in maintenance, or does not exist.");
                }

                StringBuilder trainRejectReason = new StringBuilder();
                if (!fleetClient.checkTrainAvailability(foundTrain.getId(), startTime, endTime, null, serviceDate)) {
                    throw new IllegalArgumentException("Cannot schedule trip: Fleet Service reports train " + targetTrainId + " is not operational or has active maintenance tickets.");
                }

                List<ScheduleTrip> trainTrips = dayTrips.stream()
                        .filter(t -> TrainIdUtil.matchesTrainIdentifier(t, foundTrain.getId()))
                        .filter(t -> t.getStatus() != TripStatus.CANCELLED && t.getStatus() != TripStatus.MISSED)
                        .collect(Collectors.toList());

                if (!safetyValidator.validateTrainTurnaroundAndOverlap(trip, trainTrips, trainRejectReason)) {
                    throw new IllegalArgumentException("Cannot schedule trip: " + trainRejectReason.toString());
                }
                if (!safetyValidator.validateTrainDirectionContinuity(trip, trainTrips, trainRejectReason)) {
                    throw new IllegalArgumentException("Cannot schedule trip: " + trainRejectReason.toString());
                }

                trip.setAssignedTrainId(foundTrain.getId());
                trip.setAssignedTrainName(foundTrain.getTrainNumber() != null ? foundTrain.getTrainNumber() : foundTrain.getId());

                if (!safetyValidator.validatePlatformOccupancy(trip, dayTrips, trainRejectReason)) {
                    throw new IllegalArgumentException("Cannot schedule trip: " + trainRejectReason.toString());
                }
                requestedTrain = foundTrain;
            } else {
                // System/Forecast proposals omit assignedTrainId; assign a verified operational train safely.
                StringBuilder autoAssignReason = new StringBuilder();
                TrainAssetDto autoAssigned = trainAssignmentService.findSafeTrain(trip, dayTrips, candidatePool, autoAssignReason);
                if (autoAssigned == null) {
                    throw new IllegalStateException("No safe operational train available for proposed trip " + trip.getTripCode() + ": " + autoAssignReason);
                }
                trip.setAssignedTrainId(autoAssigned.getId());
                trip.setAssignedTrainName(autoAssigned.getTrainNumber() != null ? autoAssigned.getTrainNumber() : autoAssigned.getId());
                requestedTrain = autoAssigned;
            }

            trip.setAssignmentStatus("ASSIGNED");
            trip.setAssignmentReason((isSystemCaller ? "Auto-assigned " : "Manually assigned ") +
                    (requestedTrain.getTrainNumber() != null ? requestedTrain.getTrainNumber() : requestedTrain.getId()) + " is safe.");
            trip.setOccupancyStart(trip.getStartMinutes());
            trip.setOccupancyEnd(trip.getEndMinutes());
            int seq = dayTrips.size() + 1;
            if (routeName.contains("Aluva to Thrippunithura")) {
                trip.setTrackId("T1");
                trip.setSectionIds("ALU_EDP_UP,EDP_JLN_UP,JLN_MGR_UP,MGR_TPT_UP");
                trip.setPlatformId("ALU_P" + ((seq % 2) + 1));
            } else {
                trip.setTrackId("T2");
                trip.setSectionIds("TPT_MGR_DN,MGR_JLN_DN,JLN_EDP_DN,EDP_ALU_DN");
                trip.setPlatformId("TPT_P" + ((seq % 3) + 1));
            }

            trip.setStatus(TripStatus.PROPOSED);
            ScheduleTrip saved = tripRepository.save(trip);
            pushSingleTripApprovalTask(saved,
                    hasText(request.getSource()) ? request.getSource() : (isSystemCaller ? "AI_FORECAST" : "OC"),
                    callerUserId, isSystemCaller ? "SYSTEM" : "OC");
            return saved;
        } finally {
            trainAssignmentService.clearCache();
            scheduleLock.unlock();
        }
    }

    public void deleteProposedTrip(String tripId, String callerRole, String callerName, String reason) {
        ScheduleTrip trip = tripRepository.findById(tripId)
                .orElseThrow(() -> new IllegalArgumentException("Trip not found: " + tripId));
        if (trip.getStatus() != TripStatus.PROPOSED) {
            throw new IllegalStateException("Only PROPOSED trips may be deleted.");
        }
        String actor = hasText(callerName) ? callerName.trim() : (hasText(callerRole) ? callerRole.trim() : "unknown");
        String auditReason = hasText(reason) ? reason.trim() : "Deleted by " + actor;
        trip.setChangedBy(actor);
        trip.setChangedAt(Instant.now());
        trip.setChangeReason(auditReason);
        tripRepository.save(trip);
        tripRepository.deleteById(tripId);
        log.info("Deleted proposed trip {} by {} (role: {}): {}", tripId, actor, callerRole, auditReason);
    }

    public void validateFullSchedule(List<ScheduleTrip> dayTrips) {
        String sDate = (dayTrips != null && !dayTrips.isEmpty()) ? dayTrips.get(0).getServiceDate() : TimeUtil.today();
        buildVerifiedCandidatePool(sDate);
        List<ScheduleTrip> activeTrips = dayTrips.stream()
                .filter(t -> t.getStatus() != TripStatus.CANCELLED && t.getStatus() != TripStatus.MISSED)
                .collect(Collectors.toList());

        for (ScheduleTrip trip : activeTrips) {

            StringBuilder timingError = new StringBuilder();
            if (!safetyValidator.validateHeadways(trip, activeTrips, timingError)) {
                throw new IllegalArgumentException("Schedule validation failed for trip " + trip.getTripCode() + ": " + timingError.toString());
            }
            if (!safetyValidator.validateTrackOccupancy(trip, activeTrips, timingError)) {
                throw new IllegalArgumentException("Schedule validation failed for trip " + trip.getTripCode() + ": " + timingError.toString());
            }

            if (trip.getAssignmentStatus() != null && "NOT_POSSIBLE".equalsIgnoreCase(trip.getAssignmentStatus())) {
                throw new IllegalArgumentException("Schedule contains unassigned/impossible duties. Trip " + trip.getTripCode() + " has status NOT_POSSIBLE: " + trip.getAssignmentReason());
            }

            if (trip.getAssignedTrainId() != null && !"Train Not Assigned".equalsIgnoreCase(trip.getAssignedTrainName())) {

                boolean available = fleetClient.checkTrainAvailability(trip.getAssignedTrainId(), trip.getStartTime(), trip.getEndTime(), trip.getId(), trip.getServiceDate());
                if (!available) {
                    throw new IllegalArgumentException("Train " + trip.getAssignedTrainId() + " assigned to trip " + trip.getTripCode() + " is not operational or in maintenance.");
                }

                List<ScheduleTrip> trainTrips = activeTrips.stream()
                        .filter(t -> matchesTrainIdentifier(t, trip.getAssignedTrainId()))
                        .collect(Collectors.toList());

                StringBuilder trainError = new StringBuilder();
                if (!safetyValidator.validateTrainTurnaroundAndOverlap(trip, trainTrips, trainError)) {
                    throw new IllegalArgumentException("Conflict detected for train " + trip.getAssignedTrainId() + ": " + trainError.toString());
                }
                if (!safetyValidator.validateTrainDirectionContinuity(trip, trainTrips, trainError)) {
                    throw new IllegalArgumentException("Continuity error for train " + trip.getAssignedTrainId() + ": " + trainError.toString());
                }
            }
        }

        StringBuilder platformError = new StringBuilder();
        for (ScheduleTrip trip : activeTrips) {
            if (!safetyValidator.validatePlatformOccupancy(trip, activeTrips, platformError)) {
                throw new IllegalArgumentException("Platform capacity conflict: " + platformError.toString());
            }
        }
    }

    public int approveDaySchedule(String serviceDate) {
        scheduleLock.lock();
        try {
            List<ScheduleTrip> allTrips = tripRepository.findByServiceDate(serviceDate);

            // Use one approval timestamp for the whole batch. A batch crossing
            // a minute boundary must not classify otherwise-identical trips differently.
            LocalDateTime approvalAt = TimeUtil.nowDateTime();
            List<ScheduleTrip> proposed = allTrips.stream()
                    .filter(t -> t.getStatus() == TripStatus.PROPOSED)
                    .collect(Collectors.toList());

            if (proposed.isEmpty()) {
                return 0;
            }

            List<ScheduleTrip> tripsToValidate = allTrips.stream()
                    .filter(t -> t.getStatus() == TripStatus.ACTIVE
                            || ((t.getStatus() == TripStatus.PROPOSED || t.getStatus() == TripStatus.PLANNED)
                            && !departureHasPassed(serviceDate, t.getStartMinutes(), approvalAt)))
                    .collect(Collectors.toList());

            validateFullSchedule(tripsToValidate);

            int approvedCount = 0;
            for (ScheduleTrip trip : proposed) {
                boolean missed = departureHasPassed(serviceDate, trip.getStartMinutes(), approvalAt);
                trip.setStatus(missed ? TripStatus.MISSED : TripStatus.PLANNED);
                trip.setChangedAt(Instant.now());
                trip.setChangedBy("APPROVER");
                if (missed) {
                    trip.setChangeReason("Departure time had already passed when SADA approved the schedule.");
                } else {
                    approvedCount++;
                }
            }
            tripRepository.saveAll(proposed);
            return approvedCount;
        } finally {
            scheduleLock.unlock();
        }
    }

    public int rejectDaySchedule(String serviceDate) {
        scheduleLock.lock();
        try {
            // All selected decisions in this request use the same SADA decision time.
            LocalDateTime approvalAt = TimeUtil.nowDateTime();
            List<ScheduleTrip> proposed = tripRepository.findByServiceDate(serviceDate).stream()
                    .filter(t -> t.getStatus() == TripStatus.PROPOSED)
                    .collect(Collectors.toList());
            proposed.forEach(t -> {
                t.setStatus(TripStatus.REJECTED);
                t.setChangedAt(Instant.now());
                t.setChangedBy("APPROVER");
                t.setChangeReason("Schedule proposal rejected by SADA");
            });
            tripRepository.saveAll(proposed);
            return proposed.size();
        } finally {
            scheduleLock.unlock();
        }
    }

    public Map<String, Integer> decideSelectedTrips(String serviceDate, List<String> approvedTripIds, List<String> rejectedTripIds, String callerRole, String reason) {
        scheduleLock.lock();
        try {
            // Use one decision timestamp for every trip in this approval batch.
            LocalDateTime approvalAt = TimeUtil.nowDateTime();
            List<ScheduleTrip> proposed = tripRepository.findByServiceDate(serviceDate).stream()
                    .filter(t -> t.getStatus() == TripStatus.PROPOSED)
                    .collect(Collectors.toList());
            if (proposed.isEmpty()) {
                return Map.of("approved", 0, "missed", 0, "rejected", 0);
            }

            Set<String> appSet = approvedTripIds != null ? new HashSet<>(approvedTripIds) : Set.of();
            Set<String> rejSet = rejectedTripIds != null ? new HashSet<>(rejectedTripIds) : Set.of();

            int approvedCount = 0;
            int missedCount = 0;
            int rejectedCount = 0;

            List<ScheduleTrip> modified = new ArrayList<>();
            for (ScheduleTrip t : proposed) {
                if (appSet.contains(t.getId())) {
                    boolean missed = departureHasPassed(serviceDate, t.getStartMinutes(), approvalAt);
                    t.setStatus(missed ? TripStatus.MISSED : TripStatus.PLANNED);
                    t.setChangedAt(Instant.now());
                    t.setChangedBy(hasText(callerRole) ? callerRole.replace("ROLE_", "") : "APPROVER");
                    t.setChangeReason(missed
                            ? "Departure time had already passed when SADA approved the trip."
                            : (hasText(reason) ? reason : "Selected trip approved"));
                    modified.add(t);
                    if (missed) missedCount++; else approvedCount++;
                } else if (rejSet.contains(t.getId())) {
                    t.setStatus(TripStatus.REJECTED);
                    t.setChangedAt(Instant.now());
                    t.setChangedBy(hasText(callerRole) ? callerRole.replace("ROLE_", "") : "APPROVER");
                    t.setChangeReason(hasText(reason) ? reason : "Selected trip rejected");
                    modified.add(t);
                    rejectedCount++;
                }
            }

            if (!modified.isEmpty()) {
                tripRepository.saveAll(modified);
            }
            log.info("Granular decision for {}: approved {}, rejected {}.", serviceDate, approvedCount, rejectedCount);
            return Map.of("approved", approvedCount, "missed", missedCount, "rejected", rejectedCount);
        } finally {
            scheduleLock.unlock();
        }
    }


    public int autoResolveCollisions(String serviceDate) {
        List<ScheduleTrip> trips = getTripsForDate(serviceDate);
        if (trips == null || trips.isEmpty()) {
            return 0;
        }
        int fixed = resolveScheduleCollisions(trips);
        if (fixed > 0) {
            tripRepository.saveAll(trips);
        }
        return fixed;
    }

    public int resolveScheduleCollisions(List<ScheduleTrip> trips) {
        if (trips == null || trips.isEmpty()) return 0;

        Map<String, List<ScheduleTrip>> byTrain = trips.stream()
                .filter(t -> t.getStatus() != TripStatus.CANCELLED && t.getStatus() != TripStatus.MISSED)
                .filter(t -> hasText(t.getAssignedTrainId()) || hasText(t.getAssignedTrainName()))
                .collect(Collectors.groupingBy(t -> {
                    String norm = normalizeTrainId(t.getAssignedTrainId());
                    return hasText(norm) ? norm : normalizeTrainId(t.getAssignedTrainName());
                }));

        int resolvedCount = 0;
        for (List<ScheduleTrip> trainTrips : byTrain.values()) {
            if (trainTrips.size() < 2) continue;

            boolean changed = true;
            int passes = 0;
            while (changed && passes < 10) {
                changed = false;
                passes++;
                trainTrips.sort(Comparator.comparingInt(ScheduleTrip::getStartMinutes));

                for (int i = 0; i < trainTrips.size() - 1; i++) {
                    ScheduleTrip t1 = trainTrips.get(i);
                    ScheduleTrip t2 = trainTrips.get(i + 1);
                    int minAllowedStart = t1.getEndMinutes() + 3;
                    if (t2.getStartMinutes() < minAllowedStart) {
                        int duration = Math.max(45, t2.getEndMinutes() - t2.getStartMinutes());
                        int adjustedStart = minAllowedStart;
                        int adjustedEnd = adjustedStart + duration;
                        if (adjustedStart < TimeUtil.SERVICE_START_MIN || adjustedEnd > TimeUtil.SERVICE_END_MIN) {
                            t2.setAssignedTrainId(null);
                            t2.setAssignedTrainName("Train Not Assigned");
                            t2.setAssignmentStatus("NOT_POSSIBLE");
                            t2.setChangeReason("Cannot resolve timing overlap with " + t1.getTripCode()
                                    + ": trip cannot be shifted within service hours (" + TimeUtil.SERVICE_START_MIN
                                    + "-" + TimeUtil.SERVICE_END_MIN + " min).");
                            continue;
                        }

                        int prevStart = t2.getStartMinutes();
                        int prevEnd = t2.getEndMinutes();
                        String prevStartStr = t2.getStartTime();
                        String prevEndStr = t2.getEndTime();

                        t2.setStartMinutes(adjustedStart);
                        t2.setEndMinutes(adjustedEnd);
                        t2.setStartTime(TimeUtil.formatMinutesToTime(adjustedStart));
                        t2.setEndTime(TimeUtil.formatMinutesToTime(adjustedEnd));

                        StringBuilder validationReason = new StringBuilder();
                        boolean safeAfterShift =
                                safetyValidator.validateHeadways(t2, trips, validationReason)
                                && safetyValidator.validateTrackOccupancy(t2, trips, validationReason)
                                && safetyValidator.validateTrainTurnaroundAndOverlap(t2, trainTrips, validationReason)
                                && safetyValidator.validateTrainDirectionContinuity(t2, trainTrips, validationReason)
                                && safetyValidator.validatePlatformOccupancy(t2, trips, validationReason);

                        if (!safeAfterShift) {
                            t2.setStartMinutes(prevStart);
                            t2.setEndMinutes(prevEnd);
                            t2.setStartTime(prevStartStr);
                            t2.setEndTime(prevEndStr);
                            t2.setAssignedTrainId(null);
                            t2.setAssignedTrainName("Train Not Assigned");
                            t2.setAssignmentStatus("NOT_POSSIBLE");
                            t2.setChangeReason("Cannot safely resolve overlap with " + t1.getTripCode() + ": " + validationReason);
                            log.warn("resolveScheduleCollisions: rejected shift for trip {} ({})", t2.getTripCode(), validationReason);
                        } else {
                            t2.setChangeReason("Anti-Collision Engine: Resolved timing overlap with " + t1.getTripCode());
                            resolvedCount++;
                            changed = true;
                        }
                    }
                }
            }
        }
        return resolvedCount;
    }

    public ScheduleTrip adjustTrip(String tripId, AdjustTripRequest request, String callerRole) {
        return adjustTrip(tripId, request, callerRole, "OC");
    }

    public ScheduleTrip adjustTrip(String tripId, AdjustTripRequest request, String callerRole, String callerUserId) {
        scheduleLock.lock();
        try {
            ScheduleTrip trip = tripRepository.findById(tripId)
                    .orElseThrow(() -> new IllegalArgumentException("Trip not found: " + tripId));

            if (trip.getStatus() != TripStatus.PROPOSED && trip.getStatus() != TripStatus.PLANNED) {
                throw new IllegalStateException("Only PROPOSED or PLANNED trips can be adjusted. Current status: " + trip.getStatus());
            }

            String targetTrainId = hasText(request.getAssignedTrainId()) ? request.getAssignedTrainId().trim() : trip.getAssignedTrainId();
            String targetRoute = hasText(request.getRouteName()) ? request.getRouteName().trim() : trip.getRouteName();

            int targetStartM = trip.getStartMinutes();
            if (hasText(request.getStartTime())) {
                targetStartM = parseTimeToMinutes(request.getStartTime(), trip.getStartMinutes());
            }

            int targetEndM = trip.getEndMinutes();
            if (hasText(request.getEndTime())) {
                targetEndM = parseTimeToMinutes(request.getEndTime(), trip.getEndMinutes());
            }

            if (targetEndM - targetStartM > 60) {
                throw new IllegalArgumentException("Cannot modify schedule: Maximum allowable trip duration is 60 minutes. Proposed duration: " + (targetEndM - targetStartM) + " minutes.");
            }
            if (targetEndM <= targetStartM) {
                throw new IllegalArgumentException("Cannot modify schedule: End time must be strictly after start time.");
            }
            if (targetStartM < TimeUtil.SERVICE_START_MIN || targetEndM > TimeUtil.SERVICE_END_MIN) {
                throw new IllegalArgumentException("Cannot modify schedule: Time falls outside of operating hours (05:00 - 23:00).");
            }

            List<ScheduleTrip> dayTrips = tripRepository.findByServiceDate(trip.getServiceDate());
            List<TrainAssetDto> candidatePool = buildVerifiedCandidatePool(trip.getServiceDate());

            ScheduleTrip tempTrip = new ScheduleTrip();
            tempTrip.setId(trip.getId());
            tempTrip.setTripCode(trip.getTripCode());
            tempTrip.setRouteName(targetRoute);
            tempTrip.setStartMinutes(targetStartM);
            tempTrip.setEndMinutes(targetEndM);
            tempTrip.setStartTime(TimeUtil.formatMinutesToTime(targetStartM));
            tempTrip.setEndTime(TimeUtil.formatMinutesToTime(targetEndM));
            tempTrip.setServiceDate(trip.getServiceDate());

            StringBuilder timingRejectReason = new StringBuilder();
            boolean timingSafe = safetyValidator.validateHeadways(tempTrip, dayTrips, timingRejectReason) &&
                                 safetyValidator.validateTrackOccupancy(tempTrip, dayTrips, timingRejectReason);

            if (!timingSafe) {
                throw new IllegalArgumentException("Cannot modify schedule: " + timingRejectReason.toString());
            }

            TrainAssetDto assignedTrain = null;
            StringBuilder assignmentReason = new StringBuilder();

            if (!hasText(targetTrainId) || "Train Not Assigned".equalsIgnoreCase(targetTrainId)) {
                throw new IllegalArgumentException("Cannot modify schedule: A specific Train Set ID must be provided.");
            }

            String normTrainId = normalizeTrainId(targetTrainId);
            TrainAssetDto foundTrain = candidatePool.stream()
                    .filter(t -> t.getId().equalsIgnoreCase(normTrainId))
                    .findFirst()
                    .orElse(null);

            if (foundTrain == null) {
                throw new IllegalArgumentException("Cannot modify schedule: Requested train " + targetTrainId + " is unavailable, in maintenance, or does not exist.");
            }
            final TrainAssetDto requestedTrain = foundTrain;

            StringBuilder trainRejectReason = new StringBuilder();
            boolean available = fleetClient.checkTrainAvailability(requestedTrain.getId(), tempTrip.getStartTime(), tempTrip.getEndTime(), trip.getId(), tempTrip.getServiceDate());
            if (!available) {
                throw new IllegalArgumentException("Cannot modify schedule: Fleet Service reports train " + targetTrainId + " is not operational or has active maintenance tickets.");
            }

            List<ScheduleTrip> trainTrips = dayTrips.stream()
                    .filter(t -> !t.getId().equals(trip.getId()))
                    .filter(t -> matchesTrainIdentifier(t, requestedTrain.getId()))
                    .filter(t -> t.getStatus() != TripStatus.CANCELLED && t.getStatus() != TripStatus.MISSED)
                    .collect(Collectors.toList());

            if (!safetyValidator.validateTrainTurnaroundAndOverlap(tempTrip, trainTrips, trainRejectReason)) {
                throw new IllegalArgumentException("Cannot modify schedule: " + trainRejectReason.toString());
            }

            if (!safetyValidator.validateTrainDirectionContinuity(tempTrip, trainTrips, trainRejectReason)) {
                throw new IllegalArgumentException("Cannot modify schedule: " + trainRejectReason.toString());
            }

            tempTrip.setAssignedTrainId(requestedTrain.getId());
            tempTrip.setAssignedTrainName(requestedTrain.getTrainNumber() != null ? requestedTrain.getTrainNumber() : requestedTrain.getId());
            if (!safetyValidator.validatePlatformOccupancy(tempTrip, dayTrips, trainRejectReason)) {
                throw new IllegalArgumentException("Cannot modify schedule: " + trainRejectReason.toString());
            }

            assignedTrain = requestedTrain;
            assignmentReason.append("Assigned train ").append(requestedTrain.getTrainNumber()).append(" is safe.");

            if (trip.getStatus() == TripStatus.PLANNED) {
                if ("PENDING".equalsIgnoreCase(trip.getPendingModificationStatus())) {
                    throw new IllegalStateException("A modification for this trip is already awaiting SADA approval.");
                }
                String targetTrainName = assignedTrain.getTrainNumber() != null
                        ? assignedTrain.getTrainNumber() : assignedTrain.getId();
                boolean routeA = targetRoute.contains("Aluva to Thrippunithura");
                trip.setPendingModificationStatus("PENDING");
                trip.setPendingRouteName(targetRoute);
                trip.setPendingAssignedTrainId(assignedTrain.getId());
                trip.setPendingAssignedTrainName(targetTrainName);
                trip.setPendingStartTime(tempTrip.getStartTime());
                trip.setPendingEndTime(tempTrip.getEndTime());
                trip.setPendingStartMinutes(targetStartM);
                trip.setPendingEndMinutes(targetEndM);
                trip.setPendingAssignmentReason(assignmentReason.toString());
                trip.setPendingChangeReason(hasText(request.getReason())
                        ? request.getReason().trim() : "Schedule modification requested by OC");
                trip.setPendingChangedBy(callerRole != null ? callerRole.replace("ROLE_", "") : "OC");
                trip.setPendingChangedAt(Instant.now());
                trip.setPendingTrackId(routeA ? "T1" : "T2");
                trip.setPendingSectionIds(routeA
                        ? "ALU_EDP_UP,EDP_JLN_UP,JLN_MGR_UP,MGR_TPT_UP"
                        : "TPT_MGR_DN,MGR_JLN_DN,JLN_EDP_DN,EDP_ALU_DN");
                trip.setPendingPlatformId(routeA
                        ? "ALU_P" + ((dayTrips.size() % 2) + 1)
                        : "TPT_P" + ((dayTrips.size() % 3) + 1));
                trip.setPendingOccupancyStart(targetStartM);
                trip.setPendingOccupancyEnd(targetEndM);
                ScheduleTrip saved = tripRepository.save(trip);
                try {
                    pushModificationApprovalTask(saved, callerUserId);
                } catch (Exception ex) {
                    clearPendingModification(saved);
                    tripRepository.save(saved);
                    throw new IllegalStateException(
                            "Could not submit the modification to SADA. The active schedule was left unchanged.", ex);
                }
                return saved;
            }

            if (assignedTrain != null) {
                trip.setAssignedTrainId(assignedTrain.getId());
                trip.setAssignedTrainName(assignedTrain.getTrainNumber() != null ? assignedTrain.getTrainNumber() : assignedTrain.getId());
                trip.setAssignmentStatus("ASSIGNED");
                trip.setAssignmentReason(assignmentReason.toString());

                trip.setOccupancyStart(targetStartM);
                trip.setOccupancyEnd(targetEndM);
                if (targetRoute.contains("Aluva to Thrippunithura")) {
                    trip.setTrackId("T1");
                    trip.setSectionIds("ALU_EDP_UP,EDP_JLN_UP,JLN_MGR_UP,MGR_TPT_UP");
                    trip.setPlatformId("ALU_P" + ((dayTrips.size() % 2) + 1));
                } else {
                    trip.setTrackId("T2");
                    trip.setSectionIds("TPT_MGR_DN,MGR_JLN_DN,JLN_EDP_DN,EDP_ALU_DN");
                    trip.setPlatformId("TPT_P" + ((dayTrips.size() % 3) + 1));
                }
            }

            trip.setRouteName(targetRoute);
            trip.setStartTime(tempTrip.getStartTime());
            trip.setStartMinutes(targetStartM);
            trip.setEndTime(tempTrip.getEndTime());
            trip.setEndMinutes(targetEndM);

            trip.setChangedBy(callerRole != null ? callerRole.replace("ROLE_", "") : "OC");
            trip.setChangedAt(Instant.now());
            if (hasText(request.getReason())) trip.setChangeReason(request.getReason().trim());

            return tripRepository.save(trip);
        } finally {
            scheduleLock.unlock();
        }
    }

    private void pushModificationApprovalTask(ScheduleTrip trip, String requesterUserId) {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("operation", "MODIFICATION");
        metadata.put("requestedRouteName", trip.getPendingRouteName());
        metadata.put("requestedAssignedTrainId", trip.getPendingAssignedTrainId());
        metadata.put("requestedStartTime", trip.getPendingStartTime());
        metadata.put("requestedEndTime", trip.getPendingEndTime());

        Map<String, Object> payload = new HashMap<>();
        payload.put("targetEntityId", trip.getId());
        payload.put("requestType", "SCHEDULE_PROPOSAL");
        payload.put("title", "Schedule Modification — " + trip.getTripCode() + " (" + trip.getServiceDate() + ")");
        payload.put("description", "OC requested a change to " + trip.getTripCode()
                + ". Current: " + trip.getRouteName() + " (" + trip.getStartTime() + " – " + trip.getEndTime()
                + "), train " + trip.getAssignedTrainId() + ". Requested: " + trip.getPendingRouteName()
                + " (" + trip.getPendingStartTime() + " – " + trip.getPendingEndTime()
                + "), train " + trip.getPendingAssignedTrainId() + ". Reason: " + trip.getPendingChangeReason());
        payload.put("priority", "HIGH");
        payload.put("requestedBy", hasText(requesterUserId) ? requesterUserId : "OC");
        payload.put("metadata", metadata);

        var requestSpec = loadBalancedRestClient.post()
                .uri("http://approver-service/api/approver/tasks/submit")
                .header("X-User-Id", hasText(requesterUserId) ? requesterUserId : "schedule-service")
                .header("X-User-Role", "OC");
        if (internalServiceSecret != null && !internalServiceSecret.isBlank()) {
            requestSpec.header("X-Gateway-Secret", internalServiceSecret);
        }
        requestSpec.body(payload).retrieve().toBodilessEntity();
    }

    public ScheduleTrip applyModificationDecision(String tripId, String decision, String comments) {
        scheduleLock.lock();
        try {
            ScheduleTrip trip = tripRepository.findById(tripId)
                    .orElseThrow(() -> new IllegalArgumentException("Trip not found: " + tripId));
            String result = decision == null ? "" : decision.trim().toUpperCase(Locale.ROOT);
            if (!Set.of("APPROVED", "REJECTED", "CHANGES_REQUESTED").contains(result)) {
                throw new IllegalArgumentException("Unsupported modification decision: " + decision);
            }
            if (!hasText(trip.getPendingModificationStatus())) {
                return trip;
            }
            if ("APPROVED".equals(result)) {
                trip.setRouteName(trip.getPendingRouteName());
                trip.setAssignedTrainId(trip.getPendingAssignedTrainId());
                trip.setAssignedTrainName(trip.getPendingAssignedTrainName());
                trip.setStartTime(trip.getPendingStartTime());
                trip.setEndTime(trip.getPendingEndTime());
                trip.setStartMinutes(trip.getPendingStartMinutes());
                trip.setEndMinutes(trip.getPendingEndMinutes());
                trip.setAssignmentStatus("ASSIGNED");
                trip.setAssignmentReason(trip.getPendingAssignmentReason());
                trip.setTrackId(trip.getPendingTrackId());
                trip.setSectionIds(trip.getPendingSectionIds());
                trip.setPlatformId(trip.getPendingPlatformId());
                trip.setOccupancyStart(trip.getPendingOccupancyStart());
                trip.setOccupancyEnd(trip.getPendingOccupancyEnd());
                trip.setChangedBy(trip.getPendingChangedBy());
                trip.setChangedAt(trip.getPendingChangedAt());
                trip.setChangeReason(trip.getPendingChangeReason());
                clearPendingModification(trip);
            } else if ("REJECTED".equals(result)) {
                clearPendingModification(trip);
                trip.setChangeReason("SADA rejected requested modification"
                        + (hasText(comments) ? ": " + comments.trim() : ""));
            } else {
                trip.setPendingModificationStatus("CHANGES_REQUESTED");
                if (hasText(comments)) {
                    trip.setPendingChangeReason(comments.trim());
                }
            }
            return tripRepository.save(trip);
        } finally {
            scheduleLock.unlock();
        }
    }

    private void clearPendingModification(ScheduleTrip trip) {
        trip.setPendingModificationStatus(null);
        trip.setPendingRouteName(null);
        trip.setPendingAssignedTrainId(null);
        trip.setPendingAssignedTrainName(null);
        trip.setPendingStartTime(null);
        trip.setPendingEndTime(null);
        trip.setPendingStartMinutes(null);
        trip.setPendingEndMinutes(null);
        trip.setPendingAssignmentReason(null);
        trip.setPendingChangeReason(null);
        trip.setPendingChangedBy(null);
        trip.setPendingChangedAt(null);
        trip.setPendingTrackId(null);
        trip.setPendingSectionIds(null);
        trip.setPendingPlatformId(null);
        trip.setPendingOccupancyStart(null);
        trip.setPendingOccupancyEnd(null);
    }

    private List<TrainAssetDto> buildVerifiedCandidatePool(String serviceDate) {
        List<TrainAssetDto> rawFleet = fleetClient.getAvailableTrains();
        if (rawFleet == null || rawFleet.isEmpty()) {
            log.warn("getAvailableTrains() returned empty; attempting fallback to getStandbyTrains().");
            rawFleet = fleetClient.getStandbyTrains();
        }

        MaintenanceCheckResult maintResult = maintenanceClient.fetchActiveMaintenanceTrains(serviceDate);
        if (maintResult == null || !maintResult.isAvailable()) {
            throw new DependentServiceUnavailableException(
                    "Maintenance service is unavailable; cannot verify train maintenance status for " + serviceDate + ".");
        }
        Set<String> blockedForServiceDate = maintResult.getActiveTrainIds() == null
                ? Collections.emptySet()
                : maintResult.getActiveTrainIds().stream()
                        .filter(Objects::nonNull)
                        .map(id -> id.trim().toUpperCase(Locale.ROOT))
                        .collect(Collectors.toSet());

        List<TrainAssetDto> candidatePool = (rawFleet != null ? rawFleet : new ArrayList<TrainAssetDto>()).stream()
                .filter(tr -> tr != null && tr.getId() != null && !tr.getId().isBlank())
                .filter(tr -> "IN_SERVICE".equalsIgnoreCase(tr.getStatus())
                        || "STANDBY".equalsIgnoreCase(tr.getStatus()))
                .filter(tr -> {
                    String tid = tr.getId().trim().toUpperCase(Locale.ROOT);
                    String tnum = tr.getTrainNumber() != null ? tr.getTrainNumber().trim().toUpperCase(Locale.ROOT) : "";
                    boolean isBlocked = blockedForServiceDate.contains(tid) || blockedForServiceDate.contains(tnum);
                    if (isBlocked) {
                        log.info("Train {} excluded from candidate pool for date {} because of scheduled/active maintenance.",
                                hasText(tnum) ? tnum : tid, serviceDate);
                    }
                    return !isBlocked;
                })
                .collect(Collectors.toList());

        if (candidatePool.isEmpty()) {
            throw new IllegalStateException("No available trains returned from fleet-service. Existing schedule preserved.");
        }
        return candidatePool;
    }

    private static boolean matchesTrainIdentifier(ScheduleTrip trip, String targetTrainId) {
        return com.kce.kmrl.schedule.util.TrainIdUtil.matchesTrainIdentifier(trip, targetTrainId);
    }

    private static String normalizeTrainId(String input) {
        if (input == null || input.isBlank()) return "";
        String clean = input.trim();
        String digits = clean.replaceAll("\\D+", "");
        if (!digits.isEmpty()) {
            try {
                int num = Integer.parseInt(digits);
                return String.format("TS-%02d", num);
            } catch (NumberFormatException e) {
                log.debug("Unable to parse numeric train id from '{}': {}", input, e.getMessage());
            }
        }
        return clean.toUpperCase();
    }

    private static final Map<TripStatus, Set<TripStatus>> ALLOWED_STATUS_TRANSITIONS = Map.of(
            TripStatus.PROPOSED, Set.of(TripStatus.PLANNED, TripStatus.REJECTED, TripStatus.CANCELLED, TripStatus.MISSED),
            TripStatus.PLANNED, Set.of(TripStatus.ACTIVE, TripStatus.DELAYED, TripStatus.CANCELLED, TripStatus.MISSED, TripStatus.AWAITING_REPLACEMENT),
            TripStatus.ACTIVE, Set.of(TripStatus.COMPLETED, TripStatus.DELAYED, TripStatus.CANCELLED),
            TripStatus.DELAYED, Set.of(TripStatus.ACTIVE, TripStatus.COMPLETED, TripStatus.CANCELLED, TripStatus.MISSED),
            TripStatus.AWAITING_REPLACEMENT, Set.of(TripStatus.PLANNED, TripStatus.ACTIVE, TripStatus.CANCELLED, TripStatus.MISSED)
    );

    public ScheduleTrip updateTripStatus(String tripId, StatusUpdateRequest request, String callerRole) {
        ScheduleTrip trip = tripRepository.findById(tripId)
                .orElseThrow(() -> new IllegalArgumentException("Trip not found: " + tripId));
        if (request == null || request.getStatus() == null || request.getStatus().isBlank()) {
            throw new IllegalArgumentException("Status must not be blank.");
        }

        TripStatus newStatus;
        try {
            newStatus = TripStatus.valueOf(request.getStatus().trim().toUpperCase(Locale.ENGLISH));
        } catch (IllegalArgumentException | NullPointerException ex) {
            throw new IllegalArgumentException("Unknown trip status: '" + request.getStatus() + "'. Allowed statuses: " + Arrays.toString(TripStatus.values()));
        }

        TripStatus currentStatus = trip.getStatus();
        if (currentStatus == newStatus) {
            return trip;
        }

        Set<TripStatus> allowed = ALLOWED_STATUS_TRANSITIONS.getOrDefault(currentStatus, Collections.emptySet());
        if (!allowed.contains(newStatus)) {
            throw new IllegalArgumentException("Disallowed status transition: cannot move trip from " + currentStatus + " to " + newStatus);
        }

        String role = (callerRole != null && !callerRole.isBlank())
                ? callerRole.trim().toUpperCase(Locale.ENGLISH).replace("ROLE_", "")
                : "";
        if (!"OC".equals(role) && !"SADA".equals(role) && !"SYSTEM".equals(role)) {
            throw new IllegalStateException("Unauthorized role for trip status update: " + (role.isEmpty() ? "NONE" : role));
        }

        if ((newStatus == TripStatus.ACTIVE || newStatus == TripStatus.COMPLETED)
                && !"OC".equals(role) && !"SYSTEM".equals(role)) {
            throw new IllegalStateException("Only OC or SYSTEM can explicitly dispatch or confirm completion of a trip.");
        }
        if (currentStatus == TripStatus.PROPOSED && (newStatus == TripStatus.PLANNED || newStatus == TripStatus.REJECTED)) {
            if (!"SADA".equals(role) && !"SYSTEM".equals(role)) {
                throw new IllegalStateException("Only SADA or SYSTEM callers can transition a trip from PROPOSED to " + newStatus + ". Current caller role: " + role);
            }
        }
        if ((currentStatus == TripStatus.PLANNED || currentStatus == TripStatus.ACTIVE
                || currentStatus == TripStatus.DELAYED || currentStatus == TripStatus.AWAITING_REPLACEMENT)
                && (newStatus == TripStatus.DELAYED || newStatus == TripStatus.CANCELLED || newStatus == TripStatus.DISRUPTED)) {
            if (!"OC".equals(role) && !"SYSTEM".equals(role)) {
                throw new IllegalStateException("Only OC or SYSTEM can update operational trip status to " + newStatus);
            }
        }

        LocalDateTime decisionAt = TimeUtil.nowDateTime();
        if (currentStatus == TripStatus.PROPOSED && newStatus == TripStatus.PLANNED
                && departureHasPassed(trip.getServiceDate(), trip.getStartMinutes(), decisionAt)) {
            newStatus = TripStatus.MISSED;
            trip.setChangeReason("Departure time had already passed when SADA approved the trip.");
        }

        if (newStatus == TripStatus.ACTIVE) {
            String trainId = trip.getAssignedTrainId();
            if (!hasText(trainId) || "Train Not Assigned".equalsIgnoreCase(trainId)) {
                throw new IllegalStateException("Cannot dispatch trip " + trip.getTripCode() + " without an assigned train.");
            }
            if (maintenanceClient.hasOpenTicket(trainId, trip.getAssignedTrainName(), trip.getServiceDate())) {
                throw new IllegalStateException("Cannot dispatch train " + trainId + ": active maintenance ticket or maintenance-service unavailable.");
            }
            boolean available = fleetClient.checkTrainAvailability(
                    trainId, trip.getStartTime(), trip.getEndTime(), trip.getId(), trip.getServiceDate());
            if (!available) {
                throw new IllegalStateException("Cannot dispatch train " + trainId + ": train is unavailable for this window.");
            }
            boolean fleetUpdated = fleetClient.updateTrainStatus(trainId, "IN_SERVICE");
            if (!fleetUpdated) {
                throw new DependentServiceUnavailableException(
                        "Dispatch aborted: fleet-service failed to mark train " + trainId + " IN_SERVICE.");
            }
            fleetClient.assignTrainDuty(trainId, trip.getTripCode(), trip.getRouteName());
            if (!hasText(trip.getChangeReason())) {
                trip.setChangeReason("Dispatched by " + role);
            }
        } else if (newStatus == TripStatus.COMPLETED) {
            String trainId = trip.getAssignedTrainId();
            if (hasText(trainId) && !"Train Not Assigned".equalsIgnoreCase(trainId)) {
                boolean fleetUpdated = fleetClient.updateTrainStatus(trainId, "STANDBY");
                if (!fleetUpdated) {
                    throw new DependentServiceUnavailableException(
                            "Completion confirmation aborted: fleet-service failed to return train " + trainId + " to STANDBY.");
                }
            }
            if (!hasText(trip.getChangeReason())) {
                trip.setChangeReason("Completion confirmed by " + role);
            }
        }

        trip.setStatus(newStatus);
        trip.setChangedBy(role);
        trip.setChangedAt(Instant.now());
        return tripRepository.save(trip);
    }

    private boolean departureHasPassed(String serviceDate, int startMinutes, LocalDateTime decisionAt) {
        LocalDate tripDate = LocalDate.parse(serviceDate);
        LocalDate decisionDate = decisionAt.toLocalDate();
        int decisionMinute = decisionAt.getHour() * 60 + decisionAt.getMinute();
        return tripDate.isBefore(decisionDate)
                || (tripDate.equals(decisionDate) && startMinutes <= decisionMinute);
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }

    private static int parseTimeToMinutes(String timeStr, int fallback) {
        if (!hasText(timeStr)) return fallback;
        String clean = timeStr.trim().toUpperCase(Locale.ENGLISH);

        try {
            boolean isPm = clean.contains("PM");
            boolean isAm = clean.contains("AM");
            if (isPm || isAm) {
                String numericPart = clean.replace("AM", "").replace("PM", "").trim();
                String[] parts = numericPart.split(":");
                int hours = Integer.parseInt(parts[0].trim());
                int minutes = parts.length > 1 ? Integer.parseInt(parts[1].trim()) : 0;
                if (isPm && hours < 12) hours += 12;
                if (isAm && hours == 12) hours = 0;
                return hours * 60 + minutes;
            }
        } catch (Exception e) {
            log.debug("Time '{}' did not match AM/PM format: {}", timeStr, e.getMessage());
        }

        try {
            String[] parts = clean.split(":");
            if (parts.length >= 2) {
                int hours = Integer.parseInt(parts[0].trim());
                int minutes = Integer.parseInt(parts[1].trim());
                return hours * 60 + minutes;
            }
        } catch (Exception e) {
            log.debug("Time '{}' did not match HH:mm format: {}", timeStr, e.getMessage());
        }

        try {
            LocalTime parsed = LocalTime.parse(clean, DateTimeFormatter.ISO_LOCAL_TIME);
            return parsed.getHour() * 60 + parsed.getMinute();
        } catch (Exception e) {
            log.warn("Unparseable time string '{}', using fallback {} min: {}", timeStr, fallback, e.getMessage());
        }

        return fallback;
    }
}