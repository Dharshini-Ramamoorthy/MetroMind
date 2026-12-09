package com.kce.kmrl.approver.service;

import com.kce.kmrl.approver.dto.ApprovalDecisionRequest;
import com.kce.kmrl.approver.dto.ApprovalHistoryDTO;
import com.kce.kmrl.approver.dto.ApprovalTaskDTO;
import com.kce.kmrl.approver.dto.ApproverStatsResponse;
import com.kce.kmrl.approver.entity.ApprovalHistory;
import com.kce.kmrl.approver.entity.ApprovalStatus;
import com.kce.kmrl.approver.entity.ApprovalTask;
import com.kce.kmrl.approver.entity.CallbackStatus;
import com.kce.kmrl.approver.entity.RequestType;
import com.kce.kmrl.approver.repository.ApprovalHistoryRepository;
import com.kce.kmrl.approver.repository.ApprovalTaskRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.client.loadbalancer.LoadBalanced;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.web.client.RestClient;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class ApproverServiceImpl implements ApproverService {

    private static final Logger log = LoggerFactory.getLogger(ApproverServiceImpl.class);
    private static final ZoneId KOLKATA = ZoneId.of("Asia/Kolkata");

    private final ApprovalTaskRepository taskRepository;
    private final ApprovalHistoryRepository historyRepository;
    private final RestClient loadBalancedRestClient;
    private final MongoTemplate mongoTemplate;

    private static final String SYSTEM_USER_ID = "approver-service";
    private static final String SYSTEM_USER_ROLE = "SYSTEM";

    @Value("${user.internal-secret}")
    private String userServiceInternalSecret;

    @Autowired
    public ApproverServiceImpl(
            ApprovalTaskRepository taskRepository,
            ApprovalHistoryRepository historyRepository,
            @LoadBalanced RestClient.Builder restClientBuilder,
            @Value("${approver.security.gateway-secret}") String gatewaySecret,
            MongoTemplate mongoTemplate) {
        if (gatewaySecret == null || gatewaySecret.isBlank()) {
            throw new IllegalStateException("approver.security.gateway-secret must be configured.");
        }
        this.taskRepository = taskRepository;
        this.historyRepository = historyRepository;
        this.mongoTemplate = mongoTemplate;
        this.loadBalancedRestClient = restClientBuilder
                .defaultHeader("X-Gateway-Secret", gatewaySecret)
                .build();
    }

    private String normalizeRole(String role) {
        if (role == null) return "";
        return role.replace("ROLE_", "").toUpperCase().trim();
    }

    @Override
    public ApprovalTaskDTO createApprovalTask(ApprovalTask task, String idempotencyKey) {
        if (task == null || task.getRequestType() == null) {
            throw new IllegalArgumentException("Approval task and requestType are required.");
        }

        String resolvedKey = (idempotencyKey != null && !idempotencyKey.isBlank())
                ? idempotencyKey.trim()
                : (task.getIdempotencyKey() != null && !task.getIdempotencyKey().isBlank()
                        ? task.getIdempotencyKey().trim()
                        : null);

        if (resolvedKey != null) {
            Optional<ApprovalTask> existingByKey = taskRepository.findByIdempotencyKey(resolvedKey);
            if (existingByKey.isPresent()) {
                return validateAndReturnIdempotentTask(existingByKey.get(), task, resolvedKey);
            }
            task.setIdempotencyKey(resolvedKey);
        }

        // Load older pending tasks now, but do not cancel them until the replacement is safely saved.
        List<ApprovalTask> existingPending = task.getTargetEntityId() != null && !task.getTargetEntityId().isBlank()
                ? taskRepository.findByTargetEntityIdAndRequestTypeAndStatus(
                        task.getTargetEntityId(), task.getRequestType(), ApprovalStatus.PENDING)
                : Collections.emptyList();

        LocalDateTime now = LocalDateTime.now(KOLKATA);
        task.setStatus(ApprovalStatus.PENDING);
        task.setCallbackStatus(CallbackStatus.PENDING);
        task.setCallbackError(null);
        task.setCreatedAt(now);
        task.setUpdatedAt(now);

        try {
            ApprovalTask saved = taskRepository.save(task);
            if (existingPending != null && !existingPending.isEmpty()) {
                for (ApprovalTask pendingTask : existingPending) {
                    pendingTask.setStatus(ApprovalStatus.CANCELLED);
                    pendingTask.setCallbackStatus(CallbackStatus.NOT_REQUIRED);
                    pendingTask.setUpdatedAt(LocalDateTime.now(KOLKATA));
                }
                taskRepository.saveAll(existingPending);
            }
            sendNotification("approval-submitted:" + saved.getId(), "APPROVAL_REQUESTED",
                    "Approval required: " + safeText(saved.getTitle(), "New approval request"),
                    safeText(saved.getDescription(), saved.getTitle()), null,
                    saved.getAssignedApproverRole(), saved.getId());
            return mapToDTO(saved);
        } catch (DuplicateKeyException e) {
            if (resolvedKey != null) {
                ApprovalTask existing = taskRepository.findByIdempotencyKey(resolvedKey)
                        .orElseThrow(() -> e);
                return validateAndReturnIdempotentTask(existing, task, resolvedKey);
            }
            throw e;
        }
    }

    private ApprovalTaskDTO validateAndReturnIdempotentTask(ApprovalTask existing, ApprovalTask incoming, String key) {
        if (existing.getRequestType() != incoming.getRequestType()
                || !Objects.equals(existing.getTargetEntityId(), incoming.getTargetEntityId())) {
            throw new IllegalArgumentException(
                    "Idempotency-Key '" + key + "' was already used for a different request type or target.");
        }
        return mapToDTO(existing);
    }

    @Override
    public List<ApprovalTaskDTO> getPendingTasks(String approverRole) {
        String role = normalizeRole(approverRole);
        List<ApprovalTask> pending = taskRepository.findByStatus(ApprovalStatus.PENDING);

        return pending.stream()
                .filter(task -> isRoleAllowedForTask(role, task.getRequestType()))
                .map(this::mapToDTO)
                .collect(Collectors.toList());
    }

    private boolean isRoleAllowedForTask(String normalizedRole, RequestType requestType) {
        if ("ADMIN".equals(normalizedRole)) {
            return requestType == RequestType.USER_REGISTRATION;
        }
        if ("SADA".equals(normalizedRole)) {
            return requestType != RequestType.USER_REGISTRATION;
        }
        return false;
    }

    private void assertCanDecide(ApprovalTask task, String approverRole) {
        String role = normalizeRole(approverRole);
        if ("ADMIN".equals(role)) {
            if (task.getRequestType() != RequestType.USER_REGISTRATION) {
                throw new AccessDeniedException("ADMIN can only decide User Registration approvals.");
            }
        } else if ("SADA".equals(role)) {
            if (task.getRequestType() == RequestType.USER_REGISTRATION) {
                throw new AccessDeniedException("SADA cannot decide User Registration approvals.");
            }
        } else {
            throw new AccessDeniedException("Role '" + approverRole + "' is not authorized to decide approval tasks.");
        }
    }

    @Override
    public ApprovalTaskDTO processDecision(String taskId, ApprovalDecisionRequest decision, String approverUser, String approverRole) {
        if (decision == null || decision.getDecision() == null) {
            throw new IllegalArgumentException("Decision is required.");
        }
        ApprovalStatus newStatus = decision.getDecision();
        if (newStatus != ApprovalStatus.APPROVED
                && newStatus != ApprovalStatus.REJECTED
                && newStatus != ApprovalStatus.CHANGES_REQUESTED) {
            throw new IllegalArgumentException(
                    "Submitted decision must be APPROVED, REJECTED, or CHANGES_REQUESTED (received: " + newStatus + ").");
        }
        if ((newStatus == ApprovalStatus.REJECTED || newStatus == ApprovalStatus.CHANGES_REQUESTED)
                && (decision.getComments() == null || decision.getComments().isBlank())) {
            throw new IllegalArgumentException("Comments are required when rejecting or requesting changes.");
        }

        ApprovalTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new IllegalArgumentException("Approval task not found: " + taskId));

        assertCanDecide(task, approverRole);

        if (task.getStatus() != ApprovalStatus.PENDING) {
            throw new IllegalStateException(
                    "Approval task " + taskId + " has already been decided (" + task.getStatus()
                            + "). Use /retry-callback if downstream synchronization failed.");
        }

        boolean hasCallback = requiresDownstreamCallback(task, newStatus);
        CallbackStatus initialCallbackStatus = hasCallback ? CallbackStatus.PROCESSING : CallbackStatus.NOT_REQUIRED;
        LocalDateTime now = LocalDateTime.now(KOLKATA);

        ApprovalTask claimed = claimPendingDecision(taskId, newStatus, initialCallbackStatus, now);
        if (claimed == null) {
            throw new IllegalStateException("Approval task " + taskId + " was already decided concurrently.");
        }

        ApprovalHistory history = new ApprovalHistory();
        history.setTaskId(taskId);
        history.setApproverUsername(approverUser);
        history.setDecision(newStatus);
        history.setComments(decision.getComments());
        history.setTimestamp(now);
        try {
            historyRepository.save(history);
        } catch (RuntimeException historyFailure) {
            // Do not leave a decision visible without its audit-history record.
            // Revert only if this request still owns the exact claimed state.
            try {
                if (mongoTemplate != null) {
                    Query claimedState = Query.query(Criteria.where("_id").is(taskId)
                            .and("status").is(newStatus)
                            .and("updatedAt").is(now));
                    Update rollback = new Update()
                            .set("status", ApprovalStatus.PENDING)
                            .set("callbackStatus", CallbackStatus.PENDING)
                            .set("callbackError", null)
                            .set("updatedAt", LocalDateTime.now(KOLKATA));
                    mongoTemplate.updateFirst(claimedState, rollback, ApprovalTask.class);
                } else {
                    synchronized (taskId.intern()) {
                        ApprovalTask current = taskRepository.findById(taskId).orElse(null);
                        if (current != null && current.getStatus() == newStatus
                                && Objects.equals(current.getUpdatedAt(), now)) {
                            current.setStatus(ApprovalStatus.PENDING);
                            current.setCallbackStatus(CallbackStatus.PENDING);
                            current.setCallbackError(null);
                            current.setUpdatedAt(LocalDateTime.now(KOLKATA));
                            taskRepository.save(current);
                        }
                    }
                }
            } catch (RuntimeException rollbackFailure) {
                historyFailure.addSuppressed(rollbackFailure);
                log.error("Failed to roll back approval decision after history persistence failure for task {}.",
                        taskId, rollbackFailure);
            }
            throw new IllegalStateException(
                    "Approval decision could not be recorded in history; the decision was not completed.", historyFailure);
        }

        String decisionTitle = switch (newStatus) {
            case APPROVED -> "Request approved: ";
            case REJECTED -> "Request rejected: ";
            case CHANGES_REQUESTED -> "Changes requested for: ";
            default -> "Approval updated: ";
        };
        sendNotification("approval-decision:" + taskId + ":" + newStatus,
                "APPROVAL_" + newStatus.name(),
                decisionTitle + safeText(claimed.getTitle(), taskId),
                safeText(decision.getComments(), "Your approval request has been updated."),
                claimed.getRequestedBy(), null, taskId);

        if (!hasCallback) {
            return mapToDTO(claimed);
        }

        return executeAndRecordCallback(claimed, newStatus, decision.getComments());
    }

    private void sendNotification(String eventId, String eventType, String title, String message,
                                  String recipientUserId, String recipientRole, String referenceId) {
        if ((recipientUserId == null || recipientUserId.isBlank())
                && (recipientRole == null || recipientRole.isBlank())) {
            log.warn("Skipping notification {} because no recipient was available.", eventId);
            return;
        }
        Map<String, Object> payload = new HashMap<>();
        payload.put("eventId", eventId);
        payload.put("eventType", eventType);
        payload.put("title", title);
        payload.put("message", message);
        payload.put("recipientUserId", recipientUserId);
        payload.put("recipientRole", recipientRole);
        payload.put("referenceId", referenceId);
        try {
            loadBalancedRestClient.post()
                    .uri("http://alert-service/api/v1/alerts/events")
                    .header("X-User-Id", "approver-service")
                    .header("X-User-Role", "SYSTEM")
                    .body(payload)
                    .retrieve()
                    .toBodilessEntity();
        } catch (RuntimeException notificationFailure) {
            log.warn("Could not deliver notification event {} to Alert Service: {}",
                    eventId, notificationFailure.getMessage());
        }
    }

    private String safeText(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    @Override
    public ApprovalTaskDTO retryCallback(String taskId, String approverRole) {
        ApprovalTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new IllegalArgumentException("Approval task not found: " + taskId));

        assertCanDecide(task, approverRole);

        if (task.getStatus() == ApprovalStatus.PENDING || task.getStatus() == ApprovalStatus.CANCELLED) {
            throw new IllegalStateException("Cannot retry callback for task " + taskId + " in status " + task.getStatus());
        }
        if (task.getCallbackStatus() != CallbackStatus.FAILED) {
            throw new IllegalStateException(
                    "Callback retry is only valid when callbackStatus is FAILED (current: " + task.getCallbackStatus() + ").");
        }

        ApprovalTask claimed = claimFailedCallbackForRetry(taskId);
        if (claimed == null) {
            throw new IllegalStateException("Callback retry for task " + taskId + " is already in progress or succeeded.");
        }

        String latestComments = historyRepository.findByTaskId(taskId).stream()
                .filter(h -> h.getDecision() == claimed.getStatus())
                .max(Comparator.comparing(
                        ApprovalHistory::getTimestamp,
                        Comparator.nullsFirst(Comparator.naturalOrder())))
                .map(ApprovalHistory::getComments)
                .orElse("");

        return executeAndRecordCallback(claimed, claimed.getStatus(), latestComments);
    }

    private ApprovalTask claimPendingDecision(String taskId, ApprovalStatus newStatus,
                                              CallbackStatus callbackStatus, LocalDateTime now) {
        if (mongoTemplate != null) {
            Query q = Query.query(Criteria.where("_id").is(taskId).and("status").is(ApprovalStatus.PENDING));
            Update u = new Update()
                    .set("status", newStatus)
                    .set("callbackStatus", callbackStatus)
                    .set("callbackError", null)
                    .set("updatedAt", now);
            return mongoTemplate.findAndModify(q, u, FindAndModifyOptions.options().returnNew(true), ApprovalTask.class);
        }
        synchronized (taskId.intern()) {
            ApprovalTask task = taskRepository.findById(taskId).orElse(null);
            if (task == null || task.getStatus() != ApprovalStatus.PENDING) {
                return null;
            }
            task.setStatus(newStatus);
            task.setCallbackStatus(callbackStatus);
            task.setCallbackError(null);
            task.setUpdatedAt(now);
            return taskRepository.save(task);
        }
    }

    private ApprovalTask claimFailedCallbackForRetry(String taskId) {
        LocalDateTime now = LocalDateTime.now(KOLKATA);
        if (mongoTemplate != null) {
            Query q = Query.query(Criteria.where("_id").is(taskId).and("callbackStatus").is(CallbackStatus.FAILED));
            Update u = new Update()
                    .set("callbackStatus", CallbackStatus.PROCESSING)
                    .set("callbackError", null)
                    .set("updatedAt", now);
            return mongoTemplate.findAndModify(q, u, FindAndModifyOptions.options().returnNew(true), ApprovalTask.class);
        }
        synchronized (taskId.intern()) {
            ApprovalTask task = taskRepository.findById(taskId).orElse(null);
            if (task == null || task.getCallbackStatus() != CallbackStatus.FAILED) {
                return null;
            }
            task.setCallbackStatus(CallbackStatus.PROCESSING);
            task.setCallbackError(null);
            task.setUpdatedAt(now);
            return taskRepository.save(task);
        }
    }

    private ApprovalTaskDTO executeAndRecordCallback(ApprovalTask task, ApprovalStatus decisionStatus, String comments) {
        LocalDateTime claimedAt = task.getUpdatedAt();
        LocalDateTime attemptTime = LocalDateTime.now(KOLKATA);
        try {
            if (decisionStatus == ApprovalStatus.APPROVED) {
                executeApprovalCallback(task);
            } else {
                executeRejectionOrChangesCallback(task, decisionStatus, comments);
            }
            return mapToDTO(recordCallbackResult(task, claimedAt, CallbackStatus.SUCCEEDED, null, attemptTime));
        } catch (Exception e) {
            log.error("Downstream callback FAILED for task {} (decision={}): {}", task.getId(), decisionStatus, e.getMessage(), e);
            return mapToDTO(recordCallbackResult(task, claimedAt, CallbackStatus.FAILED, e.getMessage(), attemptTime));
        }
    }

    private ApprovalTask recordCallbackResult(ApprovalTask task, LocalDateTime claimedAt,
                                              CallbackStatus status, String error, LocalDateTime attemptedAt) {
        if (mongoTemplate == null) {
            task.setCallbackStatus(status);
            task.setCallbackError(error);
            task.setCallbackAttemptedAt(attemptedAt);
            task.setUpdatedAt(attemptedAt);
            return taskRepository.save(task);
        }
        Query claimedState = Query.query(Criteria.where("_id").is(task.getId())
                .and("callbackStatus").is(CallbackStatus.PROCESSING)
                .and("updatedAt").is(claimedAt));
        Update update = new Update()
                .set("callbackStatus", status)
                .set("callbackError", error)
                .set("callbackAttemptedAt", attemptedAt)
                .set("updatedAt", attemptedAt);
        long updated = mongoTemplate.updateFirst(claimedState, update, ApprovalTask.class).getMatchedCount();
        if (updated == 0) {
            log.warn("Callback result for task {} was not written because its processing claim is no longer current.",
                    task.getId());
        }
        return taskRepository.findById(task.getId()).orElse(task);
    }

    @Scheduled(fixedDelayString = "${approver.callback.recovery-interval-ms:60000}")
    public void recoverStaleCallbacks() {
        LocalDateTime now = LocalDateTime.now(KOLKATA);
        LocalDateTime staleBefore = now.minusMinutes(10);
        Query staleProcessing = Query.query(Criteria.where("callbackStatus").is(CallbackStatus.PROCESSING)
                .and("updatedAt").lt(staleBefore));
        Update markFailed = new Update()
                .set("callbackStatus", CallbackStatus.FAILED)
                .set("callbackError", "Callback worker did not complete; manual retry is available.")
                .set("callbackAttemptedAt", now)
                .set("updatedAt", now);
        long recovered = mongoTemplate.updateMulti(staleProcessing, markFailed, ApprovalTask.class).getModifiedCount();
        if (recovered > 0) {
            log.warn("Marked {} stale approval callback(s) as FAILED so they can be retried.", recovered);
        }
    }

    private boolean requiresDownstreamCallback(ApprovalTask task, ApprovalStatus status) {
        if (task.getTargetEntityId() == null || task.getTargetEntityId().isBlank()) {
            return false;
        }
        if (task.getRequestType() == RequestType.MAINTENANCE_DEFECT) {
            return false;
        }
        if (task.getRequestType() == RequestType.FLEET_OVERRIDE && status != ApprovalStatus.APPROVED) {
            // Rejection/changes requested on a fleet override preserves the train's original status.
            return false;
        }
        if (task.getRequestType() == RequestType.SCHEDULE_PROPOSAL
                && task.getTargetEntityId().matches("\\d{4}-\\d{2}-\\d{2}")
                && status == ApprovalStatus.CHANGES_REQUESTED) {
            return false;
        }
        return true;
    }

    private boolean isModificationTask(ApprovalTask task) {
        return task.getMetadata() != null
                && "MODIFICATION".equalsIgnoreCase(String.valueOf(task.getMetadata().get("operation")));
    }

    private void executeApprovalCallback(ApprovalTask task) {
        if (task.getRequestType() == RequestType.SCHEDULE_PROPOSAL
                && task.getTargetEntityId() != null && isModificationTask(task)) {
            Map<String, String> body = Map.of("status", "APPROVED", "comments", "Approved by SADA");
            loadBalancedRestClient.post()
                    .uri("http://schedule-service/api/v1/schedule/trips/" + task.getTargetEntityId() + "/modification-decision")
                    .header("X-User-Id", SYSTEM_USER_ID)
                    .header("X-User-Role", SYSTEM_USER_ROLE)
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
            log.info("Approved pending schedule modification for trip {}", task.getTargetEntityId());
        } else if (task.getRequestType() == RequestType.SCHEDULE_PROPOSAL && task.getTargetEntityId() != null) {
            if (task.getTargetEntityId().matches("\\d{4}-\\d{2}-\\d{2}")) {
                loadBalancedRestClient.post()
                        .uri("http://schedule-service/api/v1/schedule/approve-day/" + task.getTargetEntityId())
                        .header("X-User-Id", SYSTEM_USER_ID)
                        .header("X-User-Role", SYSTEM_USER_ROLE)
                        .retrieve()
                        .toBodilessEntity();
                log.info("Approval callback executed for batch SCHEDULE_PROPOSAL targetEntityId={}", task.getTargetEntityId());
            } else {
                Map<String, String> body = Map.of("status", "PLANNED", "reason", "Approved by SADA");
                loadBalancedRestClient.patch()
                        .uri("http://schedule-service/api/v1/schedule/trips/" + task.getTargetEntityId() + "/status")
                        .header("X-User-Id", SYSTEM_USER_ID)
                        .header("X-User-Role", SYSTEM_USER_ROLE)
                        .body(body)
                        .retrieve()
                        .toBodilessEntity();
                log.info("Approval callback executed for single trip SCHEDULE_PROPOSAL tripId={}", task.getTargetEntityId());
            }
        } else if (task.getRequestType() == RequestType.CERTIFICATE_OF_FITNESS && task.getTargetEntityId() != null) {
            Map<String, String> body = Map.of("status", "COMPLETED", "comments", "CoF Approved");
            loadBalancedRestClient.patch()
                    .uri("http://maintenance-service/api/v1/maintenance/tickets/" + task.getTargetEntityId() + "/status")
                    .header("X-User-Id", SYSTEM_USER_ID)
                    .header("X-User-Role", SYSTEM_USER_ROLE)
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
            log.info("Approval callback executed for CERTIFICATE_OF_FITNESS ticketId={}: status -> COMPLETED", task.getTargetEntityId());
        } else if (task.getRequestType() == RequestType.USER_REGISTRATION && task.getTargetEntityId() != null) {
            loadBalancedRestClient.post()
                    .uri("http://user-service/api/v1/auth/internal/registrations/" + task.getTargetEntityId() + "/approve")
                    .header("X-Internal-Secret", userServiceInternalSecret)
                    .retrieve()
                    .toBodilessEntity();
            log.info("Approval callback executed for USER_REGISTRATION pendingRegistrationId={}: user account created", task.getTargetEntityId());
        } else if (task.getRequestType() == RequestType.FLEET_OVERRIDE && task.getTargetEntityId() != null) {
            String targetStatus = resolveFleetOverrideTargetStatus(task);
            Map<String, String> body = Map.of("status", targetStatus);
            loadBalancedRestClient.put()
                    .uri("http://fleet-service/api/v1/fleet/" + task.getTargetEntityId() + "/status")
                    .header("X-User-Id", SYSTEM_USER_ID)
                    .header("X-User-Role", SYSTEM_USER_ROLE)
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
            log.info("Approval callback executed for FLEET_OVERRIDE trainId={}: status -> {}",
                    task.getTargetEntityId(), targetStatus);
        }
    }

    private String resolveFleetOverrideTargetStatus(ApprovalTask task) {
        if (task.getMetadata() == null || task.getMetadata().get("targetStatus") == null) {
            throw new IllegalStateException(
                    "FLEET_OVERRIDE task " + task.getId() + " is missing explicit targetStatus in metadata.");
        }
        String raw = task.getMetadata().get("targetStatus").toString().trim().toUpperCase(Locale.ROOT);
        if (!"STANDBY".equals(raw) && !"IN_SERVICE".equals(raw) && !"IN_MAINTENANCE".equals(raw)) {
            throw new IllegalStateException(
                    "FLEET_OVERRIDE task " + task.getId() + " has invalid targetStatus: " + raw);
        }
        return raw;
    }

    private void executeRejectionOrChangesCallback(ApprovalTask task, ApprovalStatus status, String comments) {
        String note = (status == ApprovalStatus.CHANGES_REQUESTED ? "[CHANGES_REQUESTED] " : "[REJECTED] ")
                + (comments != null ? comments : "");

        if (task.getRequestType() == RequestType.SCHEDULE_PROPOSAL
                && task.getTargetEntityId() != null && isModificationTask(task)) {
            Map<String, String> body = Map.of("status", status.name(), "comments", comments != null ? comments : "");
            loadBalancedRestClient.post()
                    .uri("http://schedule-service/api/v1/schedule/trips/" + task.getTargetEntityId() + "/modification-decision")
                    .header("X-User-Id", SYSTEM_USER_ID)
                    .header("X-User-Role", SYSTEM_USER_ROLE)
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
            log.info("Applied {} decision to pending schedule modification for trip {}", status, task.getTargetEntityId());
        } else if (task.getRequestType() == RequestType.SCHEDULE_PROPOSAL && task.getTargetEntityId() != null) {
            if (task.getTargetEntityId().matches("\\d{4}-\\d{2}-\\d{2}")) {
                if (status == ApprovalStatus.REJECTED) {
                    loadBalancedRestClient.post()
                            .uri("http://schedule-service/api/v1/schedule/reject-day/" + task.getTargetEntityId())
                            .header("X-User-Id", SYSTEM_USER_ID)
                            .header("X-User-Role", SYSTEM_USER_ROLE)
                            .retrieve()
                            .toBodilessEntity();
                    log.info("Rejection callback executed for batch SCHEDULE_PROPOSAL targetEntityId={}", task.getTargetEntityId());
                }
            } else {
                Map<String, String> body = Map.of("status", "CANCELLED", "reason", note);
                loadBalancedRestClient.patch()
                        .uri("http://schedule-service/api/v1/schedule/trips/" + task.getTargetEntityId() + "/status")
                        .header("X-User-Id", SYSTEM_USER_ID)
                        .header("X-User-Role", SYSTEM_USER_ROLE)
                        .body(body)
                        .retrieve()
                        .toBodilessEntity();
                log.info("Rejection/Changes callback executed for single trip SCHEDULE_PROPOSAL tripId={}", task.getTargetEntityId());
            }
        } else if (task.getRequestType() == RequestType.CERTIFICATE_OF_FITNESS && task.getTargetEntityId() != null) {
            Map<String, String> body = Map.of("status", "IN_PROGRESS", "comments", note);
            loadBalancedRestClient.patch()
                    .uri("http://maintenance-service/api/v1/maintenance/tickets/" + task.getTargetEntityId() + "/status")
                    .header("X-User-Id", SYSTEM_USER_ID)
                    .header("X-User-Role", SYSTEM_USER_ROLE)
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
            log.info("Rejection/Changes callback executed for CERTIFICATE_OF_FITNESS ticketId={}: status -> IN_PROGRESS",
                    task.getTargetEntityId());
        } else if (task.getRequestType() == RequestType.USER_REGISTRATION && task.getTargetEntityId() != null) {
            Map<String, String> body = Map.of("reason", note);
            loadBalancedRestClient.post()
                    .uri("http://user-service/api/v1/auth/internal/registrations/" + task.getTargetEntityId() + "/reject")
                    .header("X-Internal-Secret", userServiceInternalSecret)
                    .body(body)
                    .retrieve()
                    .toBodilessEntity();
            log.info("Rejection callback executed for USER_REGISTRATION pendingRegistrationId={}", task.getTargetEntityId());
        }
    }

    @Override
    public ApproverStatsResponse getApproverStats(String approverRole) {
        String role = normalizeRole(approverRole);
        List<ApprovalTask> pending = taskRepository.findByStatus(ApprovalStatus.PENDING);
        List<ApprovalHistory> allHistory = historyRepository.findAll();

        long pendingCount = pending.stream()
                .filter(task -> isRoleAllowedForTask(role, task.getRequestType()))
                .count();

        Map<String, RequestType> taskTypeMap = loadTaskMapForHistory(allHistory).entrySet().stream()
                .collect(Collectors.toMap(Map.Entry::getKey, e -> e.getValue().getRequestType()));

        long approvedCount = allHistory.stream().filter(h -> {
            if (h.getDecision() != ApprovalStatus.APPROVED) return false;
            RequestType rt = taskTypeMap.get(h.getTaskId());
            return rt != null && isRoleAllowedForTask(role, rt);
        }).count();

        long rejectedCount = allHistory.stream().filter(h -> {
            if (h.getDecision() != ApprovalStatus.REJECTED && h.getDecision() != ApprovalStatus.CHANGES_REQUESTED) return false;
            RequestType rt = taskTypeMap.get(h.getTaskId());
            return rt != null && isRoleAllowedForTask(role, rt);
        }).count();

        ApproverStatsResponse stats = new ApproverStatsResponse();
        stats.setPendingApprovals(pendingCount);
        stats.setTotalApproved(approvedCount);
        stats.setTotalRejected(rejectedCount);
        return stats;
    }

    @Override
    public List<ApprovalHistoryDTO> getApprovalHistory(String approverRole, String approverUser) {
        String role = normalizeRole(approverRole);
        List<ApprovalHistory> allHistory = historyRepository.findAllByOrderByTimestampDesc(
                PageRequest.of(0, 500, Sort.by(Sort.Direction.DESC, "timestamp"))).getContent();
        Map<String, ApprovalTask> taskMap = loadTaskMapForHistory(allHistory);

        return allHistory.stream().filter(h -> {
            ApprovalTask task = taskMap.get(h.getTaskId());
            RequestType rt = task != null ? task.getRequestType() : null;
            if ("ADMIN".equals(role)) {
                return rt == RequestType.USER_REGISTRATION;
            } else if ("SADA".equals(role) || "SYSTEM".equals(role)) {
                return rt != RequestType.USER_REGISTRATION;
            } else if ("MDS".equals(role)) {
                return rt == RequestType.CERTIFICATE_OF_FITNESS || rt == RequestType.MAINTENANCE_DEFECT;
            } else if ("OC".equals(role)) {
                return rt == RequestType.SCHEDULE_PROPOSAL;
            }
            return false;
        }).map(h -> {
            ApprovalHistoryDTO dto = new ApprovalHistoryDTO();
            dto.setId(h.getId());
            dto.setTaskId(h.getTaskId());
            dto.setApproverUsername(h.getApproverUsername());
            dto.setDecision(h.getDecision());
            dto.setComments(h.getComments());
            dto.setTimestamp(h.getTimestamp());
            ApprovalTask task = taskMap.get(h.getTaskId());
            if (task != null) {
                dto.setTitle(task.getTitle());
                dto.setRequestType(task.getRequestType());
                dto.setCallbackStatus(task.getCallbackStatus());
                dto.setCallbackError(task.getCallbackError());
            }
            return dto;
        }).collect(Collectors.toList());
    }

    @Override
    public Page<ApprovalHistoryDTO> getApprovalHistory(
            String approverRole, String approverUser, int page, int size) {
        if (page < 0) {
            throw new IllegalArgumentException("Page must be zero or greater.");
        }
        if (size < 1 || size > 200) {
            throw new IllegalArgumentException("Page size must be between 1 and 200.");
        }
        String role = normalizeRole(approverRole);
        PageRequest pageable = PageRequest.of(page, size, Sort.by(
                Sort.Order.desc("timestamp"), Sort.Order.desc("id")));
        int scanSize = Math.max(500, size);
        long visibleBeforePage = (long) page * size;
        List<ApprovalHistoryDTO> pageContent = new ArrayList<>(size);
        long visibleTotal = 0;
        int scanPage = 0;
        Page<ApprovalHistory> batch;
        do {
            batch = historyRepository.findAllByOrderByTimestampDesc(
                    PageRequest.of(scanPage++, scanSize, Sort.by(
                            Sort.Order.desc("timestamp"), Sort.Order.desc("id"))));
            List<ApprovalHistory> history = batch.getContent();
            Map<String, ApprovalTask> taskMap = loadTaskMapForHistory(history);
            for (ApprovalHistory item : history) {
                ApprovalTask task = taskMap.get(item.getTaskId());
                RequestType type = task != null ? task.getRequestType() : null;
                boolean allowed = switch (role) {
                    case "ADMIN" -> type == RequestType.USER_REGISTRATION;
                    case "SADA", "SYSTEM" -> type != null && type != RequestType.USER_REGISTRATION;
                    case "MDS" -> type == RequestType.CERTIFICATE_OF_FITNESS
                            || type == RequestType.MAINTENANCE_DEFECT;
                    case "OC" -> type == RequestType.SCHEDULE_PROPOSAL;
                    default -> false;
                };
                if (!allowed) {
                    continue;
                }
                if (visibleTotal >= visibleBeforePage && pageContent.size() < size) {
                    ApprovalHistoryDTO dto = new ApprovalHistoryDTO();
                    dto.setId(item.getId());
                    dto.setTaskId(item.getTaskId());
                    dto.setApproverUsername(item.getApproverUsername());
                    dto.setDecision(item.getDecision());
                    dto.setComments(item.getComments());
                    dto.setTimestamp(item.getTimestamp());
                    dto.setTitle(task.getTitle());
                    dto.setRequestType(type);
                    pageContent.add(dto);
                }
                visibleTotal++;
            }
        } while (batch.hasNext());
        return new org.springframework.data.domain.PageImpl<>(pageContent, pageable, visibleTotal);
    }

    private Map<String, ApprovalTask> loadTaskMapForHistory(List<ApprovalHistory> history) {
        if (history == null || history.isEmpty()) {
            return Collections.emptyMap();
        }
        Set<String> taskIds = history.stream()
                .map(ApprovalHistory::getTaskId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<String, ApprovalTask> taskMap = new HashMap<>();
        taskRepository.findAllById(taskIds).forEach(t -> taskMap.put(t.getId(), t));
        return taskMap;
    }

    private ApprovalTaskDTO mapToDTO(ApprovalTask task) {
        ApprovalTaskDTO dto = new ApprovalTaskDTO();
        dto.setTaskId(task.getId());
        dto.setTargetEntityId(task.getTargetEntityId());
        dto.setRequestType(task.getRequestType());
        dto.setTitle(task.getTitle());
        dto.setDescription(task.getDescription());
        dto.setPriority(task.getPriority());
        dto.setStatus(task.getStatus());
        dto.setCallbackStatus(task.getCallbackStatus());
        dto.setCallbackError(task.getCallbackError());
        dto.setRequestedBy(task.getRequestedBy());
        dto.setCreatedAt(task.getCreatedAt());
        return dto;
    }
}
