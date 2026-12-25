package com.kce.kmrl.fleet.service;

import com.kce.kmrl.fleet.client.ScheduleServiceClient;
import com.kce.kmrl.fleet.config.FleetProperties;
import com.kce.kmrl.fleet.model.TrainAsset;
import com.kce.kmrl.fleet.model.TrainStatus;
import com.kce.kmrl.fleet.repository.TrainAssetRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Set;

@Service
public class NightYardEnforcer {

    private static final Logger log = LoggerFactory.getLogger(NightYardEnforcer.class);
    private static final ZoneId KOLKATA = ZoneId.of("Asia/Kolkata");

    private final TrainAssetRepository trainRepository;
    private final FleetService fleetService;
    private final ScheduleServiceClient scheduleServiceClient;
    private final FleetProperties properties;

    private static final String LEASE_COLLECTION = "fleet_scheduled_job_leases";
    private static final String NIGHT_YARD_LEASE_ID = "night-yard-enforcer";
    private static final long LEASE_SECONDS = 900L;

    @Autowired(required = false)
    private MongoTemplate mongoTemplate;

    public NightYardEnforcer(TrainAssetRepository trainRepository,
                             FleetService fleetService,
                             ScheduleServiceClient scheduleServiceClient,
                             FleetProperties properties) {
        this.trainRepository = trainRepository;
        this.fleetService = fleetService;
        this.scheduleServiceClient = scheduleServiceClient;
        this.properties = properties;
    }

    @Scheduled(fixedRateString = "${fleet.night-yard.check-interval-ms:180000}")
    public void enforceNightMaintenanceWindow() {
        if (mongoTemplate == null) {
            log.error("Skipping Night Yard enforcement because the distributed MongoDB lease store is unavailable.");
            return;
        }
        String owner = UUID.randomUUID().toString();
        if (!acquireNightYardLease(owner)) {
            return;
        }
        try {
            enforceNightMaintenanceWindowAt(LocalTime.now(KOLKATA));
        } finally {
            releaseNightYardLease(owner);
        }
    }

    private boolean acquireNightYardLease(String owner) {
        Instant now = Instant.now();
        Query query = Query.query(Criteria.where("_id").is(NIGHT_YARD_LEASE_ID)
                .andOperator(new Criteria().orOperator(
                        Criteria.where("expiresAt").lte(now),
                        Criteria.where("expiresAt").exists(false))));
        Update update = new Update()
                .set("owner", owner)
                .set("expiresAt", now.plusSeconds(LEASE_SECONDS));
        try {
            Map<?, ?> lease = mongoTemplate.findAndModify(
                    query, update, FindAndModifyOptions.options().upsert(true).returnNew(true),
                    Map.class, LEASE_COLLECTION);
            return lease != null && owner.equals(lease.get("owner"));
        } catch (DuplicateKeyException alreadyOwned) {
            log.debug("Another Fleet instance owns the Night Yard enforcement lease.");
            return false;
        } catch (RuntimeException leaseFailure) {
            log.error("Could not acquire Night Yard enforcement lease; skipping this run.", leaseFailure);
            return false;
        }
    }

    private void releaseNightYardLease(String owner) {
        try {
            mongoTemplate.remove(Query.query(Criteria.where("_id").is(NIGHT_YARD_LEASE_ID)
                    .and("owner").is(owner)), LEASE_COLLECTION);
        } catch (RuntimeException releaseFailure) {
            log.warn("Could not release Night Yard enforcement lease; it will expire automatically.",
                    releaseFailure);
        }
    }

    /**
     * Package-private helper allowing deterministic time-window testing.
     */
    void enforceNightMaintenanceWindowAt(LocalTime now) {
        int currentMinutes = now.getHour() * 60 + now.getMinute();
        int startMinutes = properties.getNightYard().getWindowStartHour() * 60;
        int endMinutes = properties.getNightYard().getWindowEndHour() * 60;

        boolean isNightMaintenanceWindow = startMinutes > endMinutes
                ? (currentMinutes >= startMinutes || currentMinutes < endMinutes)
                : (currentMinutes >= startMinutes && currentMinutes < endMinutes);

        if (!isNightMaintenanceWindow) {
            return;
        }

        List<TrainAsset> stillInService = trainRepository.findByStatus(TrainStatus.IN_SERVICE);
        if (stillInService.isEmpty()) {
            return;
        }

        ScheduleServiceClient.ScheduleCheckResult scheduleResult =
                scheduleServiceClient.findInProgressTrainIdsResult();
        if (!scheduleResult.isAvailable()) {
            log.warn("Night Maintenance Window: schedule-service unavailable — skipping automatic " +
                    "IN_SERVICE -> STANDBY transition for {} train(s) to avoid recalling active trips.",
                    stillInService.size());
            return;
        }

        Set<String> protectedTrainIds = scheduleResult.getTrainIds();
        int flipped = 0;
        int failed = 0;
        for (TrainAsset train : stillInService) {
            String trainId = train.getId() != null ? train.getId().trim().toUpperCase() : null;
            if (trainId != null && protectedTrainIds.contains(trainId)) {
                log.info("Night Maintenance Window: leaving train {} IN_SERVICE — schedule-service " +
                        "reports an in-progress trip (ACTIVE/DELAYED).", train.getId());
                continue;
            }
            try {
                fleetService.updateTrainStatus(train.getId(), TrainStatus.STANDBY);
                flipped++;
            } catch (Exception e) {
                failed++;
                log.warn("Night Maintenance Window: failed to move train {} to STANDBY: {}",
                        train.getId(), e.getMessage());
            }
        }

        if (flipped > 0 || failed > 0) {
            log.info("Night Maintenance Window active — returned {} in-service train(s) to {} " +
                    "({} failed, {} left running to finish an in-progress trip).",
                    flipped, properties.getDepot().getStandbyDepot(), failed,
                    stillInService.size() - flipped - failed);
        }
    }
}
