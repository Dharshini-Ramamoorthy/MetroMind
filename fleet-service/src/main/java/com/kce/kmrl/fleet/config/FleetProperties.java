package com.kce.kmrl.fleet.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Centralized operational and demo-seeding configuration for Fleet Service.
 */
@ConfigurationProperties(prefix = "fleet")
public class FleetProperties {

    private final Depot depot = new Depot();
    private final NightYard nightYard = new NightYard();
    private final Seed seed = new Seed();

    public Depot getDepot() {
        return depot;
    }

    public NightYard getNightYard() {
        return nightYard;
    }

    public Seed getSeed() {
        return seed;
    }

    public static class Depot {
        private String standbyDepot = "Muttom Depot Yard";
        private String standbyDefaultTrack = "Yard Staging Bay 1-Track 1";
        private String workshopDepot = "Muttom Central Workshop";
        private String workshopDefaultTrack = "Workshop Repair Bay 1";
        private String mainlineDepot = "Mainline Corridor";
        private String mainlineDefaultTrack = "Mainline Interlocking Block";

        public String getStandbyDepot() { return standbyDepot; }
        public void setStandbyDepot(String standbyDepot) { this.standbyDepot = standbyDepot; }
        public String getStandbyDefaultTrack() { return standbyDefaultTrack; }
        public void setStandbyDefaultTrack(String standbyDefaultTrack) { this.standbyDefaultTrack = standbyDefaultTrack; }
        public String getWorkshopDepot() { return workshopDepot; }
        public void setWorkshopDepot(String workshopDepot) { this.workshopDepot = workshopDepot; }
        public String getWorkshopDefaultTrack() { return workshopDefaultTrack; }
        public void setWorkshopDefaultTrack(String workshopDefaultTrack) { this.workshopDefaultTrack = workshopDefaultTrack; }
        public String getMainlineDepot() { return mainlineDepot; }
        public void setMainlineDepot(String mainlineDepot) { this.mainlineDepot = mainlineDepot; }
        public String getMainlineDefaultTrack() { return mainlineDefaultTrack; }
        public void setMainlineDefaultTrack(String mainlineDefaultTrack) { this.mainlineDefaultTrack = mainlineDefaultTrack; }
    }

    public static class NightYard {
        private long checkIntervalMs = 180000L;
        private int windowStartHour = 23;
        private int windowEndHour = 5;

        public long getCheckIntervalMs() { return checkIntervalMs; }
        public void setCheckIntervalMs(long checkIntervalMs) { this.checkIntervalMs = checkIntervalMs; }
        public int getWindowStartHour() { return windowStartHour; }
        public void setWindowStartHour(int windowStartHour) { this.windowStartHour = windowStartHour; }
        public int getWindowEndHour() { return windowEndHour; }
        public void setWindowEndHour(int windowEndHour) { this.windowEndHour = windowEndHour; }
    }

    /**
     * Demo-only startup seeding configuration. Disabled by default so real/empty
     * databases are never silently populated.
     */
    public static class Seed {
        private boolean enabled = false;
        private boolean force = false;
        private int trainCount = 25;
        private String trainModel = "Alstom Metropolis 3-Car Rake";
        private String lastServiceDate = "2026-08-01";
        private int baseMileageKm = 100000;
        private int mileageStepKm = 1250;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean enabled) { this.enabled = enabled; }
        public boolean isForce() { return force; }
        public void setForce(boolean force) { this.force = force; }
        public int getTrainCount() { return trainCount; }
        public void setTrainCount(int trainCount) { this.trainCount = trainCount; }
        public String getTrainModel() { return trainModel; }
        public void setTrainModel(String trainModel) { this.trainModel = trainModel; }
        public String getLastServiceDate() { return lastServiceDate; }
        public void setLastServiceDate(String lastServiceDate) { this.lastServiceDate = lastServiceDate; }
        public int getBaseMileageKm() { return baseMileageKm; }
        public void setBaseMileageKm(int baseMileageKm) { this.baseMileageKm = baseMileageKm; }
        public int getMileageStepKm() { return mileageStepKm; }
        public void setMileageStepKm(int mileageStepKm) { this.mileageStepKm = mileageStepKm; }
    }
}
