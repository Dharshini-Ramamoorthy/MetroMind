package com.kce.kmrl.schedule.service;

import com.kce.kmrl.schedule.repository.ScheduleTripRepository;
import com.kce.kmrl.schedule.util.TimeUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Service;

import java.util.List;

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
        List<?> existingTrips = tripRepository.findByServiceDate(today);
        if (existingTrips == null || existingTrips.isEmpty()) {
            log.info("No schedule found for {} on startup — skipping automatic timetable generation (planner trigger required).", today);
            return;
        }

        // Do not mark elapsed PLANNED trips as MISSED during startup. The
        // lifecycle scheduler will catch up PLANNED -> ACTIVE -> COMPLETED
        // transitions using the scheduled time window and update fleet state.
        log.info("Existing schedule for {} found ({} trips) — lifecycle reconciliation delegated to the scheduler.",
                today, existingTrips.size());
    }
}
