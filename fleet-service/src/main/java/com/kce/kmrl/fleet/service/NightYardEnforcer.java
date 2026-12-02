package com.kce.kmrl.fleet.service;

import com.kce.kmrl.fleet.client.ScheduleServiceClient;
import com.kce.kmrl.fleet.config.FleetProperties;
import com.kce.kmrl.fleet.model.TrainAsset;
import com.kce.kmrl.fleet.model.TrainStatus;
import com.kce.kmrl.fleet.repository.TrainAssetRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

@Service
public class NightYardEnforcer {

    private static final Logger log = LoggerFactory.getLogger(NightYardEnforcer.class);
    private static final ZoneId KOLKATA = ZoneId.of("Asia/Kolkata");

    private final TrainAssetRepository trainRepository;
    private final FleetService fleetService;
    private final ScheduleServiceClient scheduleServiceClient;
    private final FleetProperties properties;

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
        enforceNightMaintenanceWindowAt(LocalTime.now(KOLKATA));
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
