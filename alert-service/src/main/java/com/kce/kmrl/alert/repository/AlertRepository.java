package com.kce.kmrl.alert.repository;

import com.kce.kmrl.alert.entity.Alert;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.List;

public interface AlertRepository extends MongoRepository<Alert, String> {

    List<Alert> findAllByOrderByCreatedAtDesc();

    List<Alert> findByTargetUserIdOrderByCreatedAtDesc(String targetUserId);

    List<Alert> findByTargetRolesContainingOrderByCreatedAtDesc(String role);
}