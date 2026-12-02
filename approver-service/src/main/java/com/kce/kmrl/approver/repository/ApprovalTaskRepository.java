package com.kce.kmrl.approver.repository;

import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

import com.kce.kmrl.approver.entity.ApprovalStatus;
import com.kce.kmrl.approver.entity.ApprovalTask;
import com.kce.kmrl.approver.entity.RequestType;

import java.util.List;
import java.util.Optional;

@Repository
public interface ApprovalTaskRepository extends MongoRepository<ApprovalTask, String> {
    List<ApprovalTask> findByStatus(ApprovalStatus status);
    List<ApprovalTask> findByTargetEntityId(String targetEntityId);
    List<ApprovalTask> findByTargetEntityIdAndRequestTypeAndStatus(
            String targetEntityId, RequestType requestType, ApprovalStatus status);
    Optional<ApprovalTask> findByIdempotencyKey(String idempotencyKey);
    long countByStatus(ApprovalStatus status);
}
