package com.kce.kmrl.schedule.service;

import com.kce.kmrl.schedule.model.ScheduleTrip;
import com.kce.kmrl.schedule.model.TripStatus;
import com.kce.kmrl.schedule.repository.ScheduleTripRepository;
import com.kce.kmrl.schedule.util.TimeUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.stream.Collectors;

@Service
public class DataInitializerService implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(DataInitializerService.class);

    private final ScheduleTripRepository tripRepository;

    public DataInitializerService(ScheduleTripRepository tripRepository) {
        this.tripRepository = tripRepository;
    }

    @Override
    public void run(String... args) {
        String today = TimeUtil.today();
        List<ScheduleTrip> existingTrips = tripRepository.findByServiceDate(today);
        if (existingTrips == null || existingTrips.isEmpty()) {
            log.info("No schedule found for {} on startup — skipping automatic timetable generation (planner trigger required).", today);
            return;
        }
        log.info("Existing schedule for {} found ({} trips) — reconciling elapsed trips only.", today, existingTrips.size());
        reconcileAfterRestart(existingTrips);
    }

    private void reconcileAfterRestart(List<ScheduleTrip> todaysTrips) {
        int currentMinutes = TimeUtil.nowMinutes();
        List<ScheduleTrip> missed = todaysTrips.stream()
                .filter(t -> {
                    if (t.getStatus() == TripStatus.PLANNED || t.getStatus() == TripStatus.ACTIVE) {
                        return t.getEndMinutes() <= currentMinutes;
                    }
                    if (t.getStatus() == TripStatus.DELAYED) {
                        Integer effectiveEnd = (t.getActualEndMinutes() != null && t.getActualEndMinutes() > t.getEndMinutes())
                                ? t.getActualEndMinutes()
                                : (t.getDelayMinutes() != null && t.getDelayMinutes() > 0 ? t.getEndMinutes() + t.getDelayMinutes() : null);
                        return effectiveEnd != null && effectiveEnd <= currentMinutes;
                    }
                    return false;
                })
                .collect(Collectors.toList());
        if (missed.isEmpty()) {
            return;
        }
        for (ScheduleTrip t : missed) {
            t.setStatus(TripStatus.COMPLETED);
        }
        tripRepository.saveAll(missed);
        log.info("Restart reconciliation: {} trip(s) whose window elapsed marked COMPLETED.", missed.size());
    }
}
