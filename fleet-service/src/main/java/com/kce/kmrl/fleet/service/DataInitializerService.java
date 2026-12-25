package com.kce.kmrl.fleet.service;

import com.kce.kmrl.fleet.config.FleetProperties;
import com.kce.kmrl.fleet.model.AuditLedgerEntry;
import com.kce.kmrl.fleet.model.TrainAsset;
import com.kce.kmrl.fleet.model.TrainStatus;
import com.kce.kmrl.fleet.repository.AuditLedgerRepository;
import com.kce.kmrl.fleet.repository.TrainAssetRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;

import java.util.ArrayList;
import java.util.List;

/**
 * Explicit demo-only startup seeder.
 * Disabled by default ({@code fleet.seed.enabled=false}) so empty or production
 * databases are never silently populated. Existing records are only cleared when
 * BOTH {@code fleet.seed.enabled=true} and {@code fleet.seed.force=true}.
 */
@Service
public class DataInitializerService implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(DataInitializerService.class);

    private static final String[] DEMO_RIVER_NAMES = {
        "Periyar", "Pamba", "Kabani", "Bhavani", "Chaliyar", "Bharathapuzha", "Meenachil",
        "Kaveri", "Muvattupuzha", "Chalakkudy", "Achankovil", "Manimala", "Pamba-II",
        "Neyyar", "Kallada", "Valapattanam", "Karatoya", "Gayathri", "Siruvani",
        "Korapuzha", "Irikkur", "Thanikkudam", "Kuthiran", "Pennar", "Chaliyar-II"
    };

    private final TrainAssetRepository trainRepository;
    private final AuditLedgerRepository ledgerRepository;
    private final FleetProperties properties;

    @Value("${spring.profiles.active:}")
    private String activeProfiles;

    public DataInitializerService(TrainAssetRepository trainRepository,
                                  AuditLedgerRepository ledgerRepository,
                                  FleetProperties properties) {
        this.trainRepository = trainRepository;
        this.ledgerRepository = ledgerRepository;
        this.properties = properties;
    }

    @Override
    public void run(String... args) {
        FleetProperties.Seed seed = properties.getSeed();
        if (!seed.isEnabled()) {
            log.info("Demo fleet seeding is disabled (fleet.seed.enabled=false) — skipping startup seed.");
            return;
        }

        boolean demoProfile = java.util.Arrays.stream(
                        activeProfiles == null ? new String[0] : activeProfiles.split(","))
                .map(String::trim)
                .map(String::toLowerCase)
                .anyMatch(profile -> profile.equals("dev") || profile.equals("test"));
        if (!demoProfile) {
            throw new IllegalStateException(
                    "Fleet demo seeding is allowed only with the dev or test Spring profile.");
        }

        long existing = trainRepository.count();
        if (existing > 0 && !seed.isForce()) {
            log.info("Fleet database already has {} trainset(s) and fleet.seed.force=false — preserving existing records.", existing);
            return;
        }

        if (existing > 0 && seed.isForce()) {
            log.warn("fleet.seed.enabled=true and fleet.seed.force=true — clearing existing demo fleet and ledger collections.");
            trainRepository.deleteAll();
            ledgerRepository.deleteAll();
        }

        if (seed.getTrainCount() <= 0) {
            throw new IllegalArgumentException("fleet.seed.train-count must be > 0");
        }
        if (seed.getBaseMileageKm() < 0 || seed.getMileageStepKm() < 0) {
            throw new IllegalArgumentException("fleet.seed mileage settings must be >= 0");
        }

        int count = seed.getTrainCount();
        String standbyDepot = properties.getDepot().getStandbyDepot();
        List<TrainAsset> seeded = new ArrayList<>(count);

        for (int i = 1; i <= count; i++) {
            String padId = String.format("%02d", i);
            String id = "TS-" + padId;
            String river = DEMO_RIVER_NAMES[(i - 1) % DEMO_RIVER_NAMES.length];
            String name = "KMRL Set " + padId + " (" + river + ")";
            String track = "Yard Staging Bay " + ((i - 1) / 3 + 1) + "-Track " + ((i - 1) % 3 + 1);
            int health = 91 + (i % 8);
            int brakePressure = 890 + (i * 2);
            int mileage = seed.getBaseMileageKm() + (i * seed.getMileageStepKm());

            TrainAsset train = new TrainAsset(
                id, name, seed.getTrainModel(), TrainStatus.STANDBY,
                standbyDepot, track, null, null, health,
                seed.getLastServiceDate(), brakePressure, mileage
            );
            train.setMileageAtLastServiceKm(train.getTotalMileageKm());
            seeded.add(train);
        }
        trainRepository.saveAll(seeded);

        log.info("Demo fleet initialization complete: seeded {} trainset(s) on STANDBY (no synthetic audit ledger entries created).", seeded.size());
    }
}
