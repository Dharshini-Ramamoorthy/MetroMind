package com.kce.kmrl.repository;

import com.kce.kmrl.entity.Maintenance;
import com.kce.kmrl.entity.MaintenanceStatus;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;

@Repository
public interface MaintenanceRepository extends MongoRepository<Maintenance, String> {
    List<Maintenance> findByTrainNumber(String trainNumber);
    List<Maintenance> findByTrainNumberIgnoreCase(String trainNumber);
    java.util.Optional<Maintenance> findByTrainNumberIgnoreCaseAndCreationIdempotencyKey(
            String trainNumber, String creationIdempotencyKey);
    List<Maintenance> findByStatusAndPlannedMaintenanceDateLessThanEqual(
        MaintenanceStatus status, LocalDate date);
    List<Maintenance> findByFleetStatusSyncFailedTrue();
}
