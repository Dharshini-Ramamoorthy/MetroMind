package com.kce.kmrl.service;

import com.kce.kmrl.dto.CertificateOfFitnessRequest;
import com.kce.kmrl.dto.CreateTicketRequest;
import com.kce.kmrl.dto.MaintenanceResponse;
import com.kce.kmrl.entity.Maintenance;
import com.kce.kmrl.entity.MaintenanceStatus;
import com.kce.kmrl.entity.RepairType;
import com.kce.kmrl.entity.TrainWithdrawalStatus;
import com.kce.kmrl.exception.DependentServiceUnavailableException;
import com.kce.kmrl.exception.InvalidRequestException;
import com.kce.kmrl.exception.TicketNotFoundException;
import com.kce.kmrl.exception.WithdrawalFailedException;
import com.kce.kmrl.repository.MaintenanceRepository;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.client.loadbalancer.LoadBalanced;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.multipart.MultipartFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Service
public class MaintenanceServiceImpl implements MaintenanceService {

    private static final Logger log = LoggerFactory.getLogger(MaintenanceServiceImpl.class);
    private static final String SYSTEM_USER_ID   = "maintenance-service";
    private static final String SYSTEM_USER_ROLE = "SYSTEM";

    private static final Set<MaintenanceStatus> UNRESOLVED =
            EnumSet.of(MaintenanceStatus.OPEN, MaintenanceStatus.SCHEDULED,
                       MaintenanceStatus.IN_PROGRESS, MaintenanceStatus.PENDING_CLOSURE);

    private static final Set<String> ALLOWED_COF_EXTENSIONS =
            Set.of(".pdf", ".png", ".jpg", ".jpeg");

    private static final String TRAIN_CREATION_LOCK_COLLECTION = "maintenance_train_locks";

    @Value("${maintenance.operational.timezone:Asia/Kolkata}")
    private String operationalTimezone = "Asia/Kolkata";

    @Value("${maintenance.activation-claim.ttl-seconds:120}")
    private long activationClaimTtlSeconds = 120L;

    @Value("${maintenance.creation-lock.ttl-seconds:60}")
    private long creationLockTtlSeconds = 60L;

    @Value("${maintenance.cof.max-file-size-bytes:10485760}")
    private long maxCofFileSizeBytes = 10_485_760L;

    private final MaintenanceRepository maintenanceRepository;
    private final RestClient loadBalancedRestClient;
    private final Path uploadDir;
    private final MongoTemplate mongoTemplate;
    private final String instanceId = UUID.randomUUID().toString();
    private final Set<String> inMemoryClaims = ConcurrentHashMap.newKeySet();

    public MaintenanceServiceImpl(
            MaintenanceRepository maintenanceRepository,
            @LoadBalanced RestClient.Builder restClientBuilder,
            @Value("${maintenance.cof.upload-dir:./cof-uploads}") String uploadDirPath,
            @Value("${maintenance.security.gateway-secret}") String gatewaySecret) {
        this(maintenanceRepository, restClientBuilder, uploadDirPath, gatewaySecret, null);
    }

    @Autowired
    public MaintenanceServiceImpl(
            MaintenanceRepository maintenanceRepository,
            @LoadBalanced RestClient.Builder restClientBuilder,
            @Value("${maintenance.cof.upload-dir:./cof-uploads}") String uploadDirPath,
            @Value("${maintenance.security.gateway-secret}") String gatewaySecret,
            MongoTemplate mongoTemplate) {
        if (gatewaySecret == null || gatewaySecret.isBlank()) {
            throw new IllegalStateException("maintenance.security.gateway-secret must be configured.");
        }
        this.maintenanceRepository = maintenanceRepository;
        this.mongoTemplate = mongoTemplate;
        RestClient.Builder builder = restClientBuilder.defaultHeader("X-Gateway-Secret", gatewaySecret);
        this.loadBalancedRestClient = builder.build();
        this.uploadDir = Paths.get(uploadDirPath).toAbsolutePath().normalize();
        try { Files.createDirectories(this.uploadDir); }
        catch (IOException e) { throw new IllegalStateException("Could not create CoF upload directory: " + this.uploadDir, e); }
    }

    @PostConstruct
    public void ensureLockIndexes() {
        if (mongoTemplate == null) {
            throw new IllegalStateException("MongoTemplate is required for distributed maintenance ticket creation locks.");
        }
        if (creationLockTtlSeconds < 15L) {
            throw new IllegalStateException("maintenance.creation-lock.ttl-seconds must be at least 15.");
        }
        try {
            mongoTemplate.indexOps(TRAIN_CREATION_LOCK_COLLECTION)
                    .ensureIndex(new Index("trainNumber", Sort.Direction.ASC).unique());
            mongoTemplate.indexOps(TRAIN_CREATION_LOCK_COLLECTION)
                    .ensureIndex(new Index("expiresAt", Sort.Direction.ASC).expire(0));
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Failed to ensure distributed lock indexes on " + TRAIN_CREATION_LOCK_COLLECTION + ": " + e.getMessage(), e);
        }
    }

    private LocalDate todayKolkata() {
        return LocalDate.now(ZoneId.of(operationalTimezone));
    }

    @Override
    public MaintenanceResponse createTicket(CreateTicketRequest request) {
        if (request == null || request.getTrainNumber() == null || request.getTrainNumber().isBlank()) {
            throw new InvalidRequestException("Train number is required.");
        }
        String trainNumber = request.getTrainNumber().trim().toUpperCase(Locale.ROOT);
        request.setTrainNumber(trainNumber);
        String idempotencyKey = request.getIdempotencyKey() != null && !request.getIdempotencyKey().isBlank()
                ? request.getIdempotencyKey().trim() : null;
        request.setIdempotencyKey(idempotencyKey);
        if (idempotencyKey != null) {
            Maintenance existingByKey = findIdempotentTicket(request, trainNumber, idempotencyKey);
            if (existingByKey != null) {
                ensureMaintenanceDefectApproval(existingByKey);
                return mapToResponse(existingByKey);
            }
        }

        String lockHolder = UUID.randomUUID().toString();
        acquireTrainCreationLock(trainNumber, lockHolder);
        AtomicBoolean lockLost = new AtomicBoolean(false);
        ScheduledExecutorService renewal = startTrainCreationLockRenewal(trainNumber, lockHolder, lockLost);
        try {
            if (idempotencyKey != null) {
                Maintenance existingByKey = findIdempotentTicket(request, trainNumber, idempotencyKey);
                if (existingByKey != null) {
                    ensureMaintenanceDefectApproval(existingByKey);
                    return mapToResponse(existingByKey);
                }
            }
            List<Maintenance> existing = maintenanceRepository.findByTrainNumberIgnoreCase(trainNumber);
            boolean hasUnresolved = existing.stream().anyMatch(m -> UNRESOLVED.contains(m.getStatus()));
            if (hasUnresolved) {
                throw new InvalidRequestException("Train " + trainNumber + " already has an unresolved maintenance ticket.");
            }
            verifyTrainExistsOnFleet(trainNumber);
            if (lockLost.get()) {
                throw new IllegalStateException("Maintenance ticket creation lock was lost; retry the request.");
            }
            MaintenanceResponse created = request.getRepairType() == RepairType.ROUTINE_CHECK
                    ? createRoutineCheckTicket(request)
                    : createImmediateWithdrawalTicket(request);
            Maintenance savedTicket = maintenanceRepository.findById(created.getId())
                    .orElseThrow(() -> new TicketNotFoundException(created.getId()));
            ensureMaintenanceDefectApproval(savedTicket);
            sendMaintenanceNotification(
                    "maintenance-ticket-created:" + created.getId(),
                    "MAINTENANCE_TICKET_CREATED",
                    "Maintenance ticket created: " + created.getTrainNumber(),
                    "Your maintenance ticket " + created.getId() + " was created with status " + created.getStatus() + ".",
                    currentUserId(), created.getId());
            return mapToResponse(savedTicket);
        } finally {
            renewal.shutdownNow();
            releaseTrainCreationLock(trainNumber, lockHolder);
        }
    }

    private Maintenance findIdempotentTicket(CreateTicketRequest request, String trainNumber, String idempotencyKey) {
        Maintenance existing = maintenanceRepository
                .findByTrainNumberIgnoreCaseAndCreationIdempotencyKey(trainNumber, idempotencyKey)
                .orElse(null);
        if (existing == null) {
            return null;
        }
        boolean sameRequest = existing.getRepairType() == request.getRepairType()
                && Objects.equals(existing.getDescription(), request.getDescription());
        if (!sameRequest) {
            throw new InvalidRequestException(
                    "Idempotency key was already used for a different maintenance ticket request.");
        }
        return existing;
    }

    private void acquireTrainCreationLock(String trainNumber, String lockHolder) {
        if (mongoTemplate == null) {
            throw new IllegalStateException("Cannot create maintenance tickets without the distributed lock store.");
        }
        String normalized = trainNumber.toUpperCase(Locale.ROOT);
        Instant now = Instant.now();
        try {
            mongoTemplate.remove(Query.query(
                    Criteria.where("trainNumber").is(normalized).and("expiresAt").lt(now)),
                    TRAIN_CREATION_LOCK_COLLECTION);

            Map<String, Object> doc = new HashMap<>();
            doc.put("trainNumber", normalized);
            doc.put("holderId", lockHolder);
            doc.put("expiresAt", now.plusSeconds(creationLockTtlSeconds));
            mongoTemplate.insert(doc, TRAIN_CREATION_LOCK_COLLECTION);
        } catch (DuplicateKeyException e) {
            throw new InvalidRequestException("A maintenance ticket is already being created for train " + trainNumber + ". Please retry.");
        }
    }

    private ScheduledExecutorService startTrainCreationLockRenewal(
            String trainNumber, String lockHolder, AtomicBoolean lockLost) {
        long intervalSeconds = Math.max(5L, creationLockTtlSeconds / 3L);
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "maintenance-lock-renewal-" + trainNumber);
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleAtFixedRate(() -> {
            try {
                Query query = Query.query(Criteria.where("trainNumber").is(trainNumber.toUpperCase(Locale.ROOT))
                        .and("holderId").is(lockHolder));
                Update update = new Update().set("expiresAt", Instant.now().plusSeconds(creationLockTtlSeconds));
                if (mongoTemplate.updateFirst(query, update, TRAIN_CREATION_LOCK_COLLECTION).getMatchedCount() == 0) {
                    lockLost.set(true);
                    log.error("Maintenance ticket creation lock was lost for train {}.", trainNumber);
                }
            } catch (Exception e) {
                lockLost.set(true);
                log.error("Failed to renew maintenance ticket creation lock for train {}: {}",
                        trainNumber, e.getMessage());
            }
        }, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
        return executor;
    }

    private void releaseTrainCreationLock(String trainNumber, String lockHolder) {
        if (mongoTemplate == null) {
            return;
        }
        try {
            mongoTemplate.remove(Query.query(
                    Criteria.where("trainNumber").is(trainNumber.toUpperCase(Locale.ROOT))
                            .and("holderId").is(lockHolder)),
                    TRAIN_CREATION_LOCK_COLLECTION);
        } catch (Exception e) {
            log.warn("Failed to release creation lock for train {}: {}", trainNumber, e.getMessage());
        }
    }

    private MaintenanceResponse createRoutineCheckTicket(CreateTicketRequest request) {
        LocalDate today = todayKolkata();
        LocalDate plannedDate = request.getPlannedMaintenanceDate();
        if (plannedDate == null) {
            plannedDate = today.plusDays(1);
        }
        if (!plannedDate.isAfter(today)) {
            throw new InvalidRequestException("plannedMaintenanceDate must be a future date (received: " + plannedDate + ").");
        }
        Maintenance m = new Maintenance();
        m.setTrainNumber(request.getTrainNumber());
        m.setDescription(request.getDescription());
        m.setRepairType(RepairType.ROUTINE_CHECK);
        m.setPlannedMaintenanceDate(plannedDate);
        m.setStatus(MaintenanceStatus.SCHEDULED);
        m.setCreatedBy(request.getCreatedBy());
        m.setCreationIdempotencyKey(request.getIdempotencyKey());
        m.setCreatedAt(Instant.now());
        m.setTrainPulled(false);
        m.setWithdrawalStatus(TrainWithdrawalStatus.NOT_REQUIRED);
        Maintenance saved = maintenanceRepository.save(m);
        log.info("ROUTINE_CHECK ticket {} created for train {} — planned date: {}.", saved.getId(), saved.getTrainNumber(), plannedDate);
        return mapToResponse(saved);
    }

    private MaintenanceResponse createImmediateWithdrawalTicket(CreateTicketRequest request) {
        if (request.getPlannedMaintenanceDate() != null) {
            throw new InvalidRequestException("plannedMaintenanceDate must not be set for repair type " + request.getRepairType() + ".");
        }
        Maintenance m = new Maintenance();
        m.setTrainNumber(request.getTrainNumber());
        m.setDescription(request.getDescription());
        m.setRepairType(request.getRepairType());
        m.setStatus(MaintenanceStatus.OPEN);
        m.setCreatedBy(request.getCreatedBy());
        m.setCreationIdempotencyKey(request.getIdempotencyKey());
        m.setCreatedAt(Instant.now());
        m.setTrainPulled(false);
        m.setWithdrawalStatus(TrainWithdrawalStatus.WITHDRAWAL_PENDING);
        Maintenance saved = maintenanceRepository.save(m);
        try {
            withdrawTrainFromSchedule(saved.getTrainNumber(), saved.getId());
        } catch (WithdrawalFailedException e) {
            saved.setTrainPulled(false);
            saved.setWithdrawalStatus(TrainWithdrawalStatus.WITHDRAWAL_FAILED);
            saved = maintenanceRepository.save(saved);
            log.error("{}", e.getMessage());
            return mapToResponse(saved);
        }
        saved = completeWithdrawalAndPersist(saved);
        saved = syncFleetTrainStatus(saved, "IN_MAINTENANCE");
        log.info("Ticket {} ({}) created for train {}. Train is IN_MAINTENANCE (fleetSyncFailed={}).",
                saved.getId(), saved.getRepairType(), saved.getTrainNumber(), saved.isFleetStatusSyncFailed());
        return mapToResponse(saved);
    }

    @Override
    public MaintenanceResponse beginRoutineMaintenance(String ticketId) {
        Maintenance ticket = maintenanceRepository.findById(ticketId).orElseThrow(() -> new TicketNotFoundException(ticketId));
        if (ticket.getRepairType() != RepairType.ROUTINE_CHECK) {
            throw new InvalidRequestException("begin-routine-maintenance is only valid for ROUTINE_CHECK tickets. This ticket has repairType: " + ticket.getRepairType());
        }
        if (ticket.getStatus() != MaintenanceStatus.SCHEDULED) {
            throw new InvalidRequestException("begin-routine-maintenance requires status SCHEDULED. Current: " + ticket.getStatus());
        }
        LocalDate today = todayKolkata();
        LocalDate plannedDate = ticket.getPlannedMaintenanceDate();
        if (today.isBefore(plannedDate)) {
            throw new InvalidRequestException("Cannot begin routine maintenance before planned date " + plannedDate + " (today is " + today + ").");
        }
        ticket.setWithdrawalStatus(TrainWithdrawalStatus.WITHDRAWAL_PENDING);
        ticket = maintenanceRepository.save(ticket);
        try {
            withdrawTrainFromSchedule(ticket.getTrainNumber(), ticketId);
        } catch (WithdrawalFailedException e) {
            ticket.setTrainPulled(false);
            ticket.setWithdrawalStatus(TrainWithdrawalStatus.WITHDRAWAL_FAILED);
            ticket.setStatus(MaintenanceStatus.SCHEDULED);
            maintenanceRepository.save(ticket);
            log.error("Schedule withdrawal failed in beginRoutineMaintenance for ticket {} (train {}): {}",
                    ticketId, ticket.getTrainNumber(), e.getMessage());
            throw e;
        }
        Maintenance saved = completeWithdrawalAndPersist(ticket);
        saved = syncFleetTrainStatus(saved, "IN_MAINTENANCE");
        log.info("Routine maintenance begun for ticket {} (train {}). Train is IN_MAINTENANCE (fleetSyncFailed={}).",
                ticketId, ticket.getTrainNumber(), saved.isFleetStatusSyncFailed());
        return mapToResponse(saved);
    }

    private Maintenance completeWithdrawalAndPersist(Maintenance ticket) {
        ticket.setTrainPulled(true);
        ticket.setWithdrawalStatus(TrainWithdrawalStatus.PULLED);
        ticket.setTrainPulledAt(Instant.now());
        ticket.setStatus(MaintenanceStatus.IN_PROGRESS);
        try {
            return maintenanceRepository.save(ticket);
        } catch (Exception saveEx) {
            log.error("CRITICAL: Schedule withdrawal succeeded for ticket {} (train {}), but persisting PULLED/IN_PROGRESS state failed: {}",
                    ticket.getId(), ticket.getTrainNumber(), saveEx.getMessage(), saveEx);
            throw new IllegalStateException(
                    "Schedule withdrawal succeeded for train " + ticket.getTrainNumber()
                            + ", but failed to persist ticket " + ticket.getId() + ": " + saveEx.getMessage(), saveEx);
        }
    }

    @Scheduled(fixedRate = 20000)
    public void autoActivateScheduledMaintenance() {
        LocalDate today = todayKolkata();
        List<Maintenance> scheduled = maintenanceRepository.findByStatusAndPlannedMaintenanceDateLessThanEqual(
                MaintenanceStatus.SCHEDULED, today);
        for (Maintenance candidate : scheduled) {
            Maintenance ticket = tryClaimForActivation(candidate);
            if (ticket == null) {
                log.debug("Scheduled ticket {} already claimed for activation by another worker/instance; skipping.",
                        candidate.getId());
                continue;
            }
            try {
                log.info("Auto-activating scheduled routine maintenance on date {} for ticket {} (train {})",
                        ticket.getPlannedMaintenanceDate(), ticket.getId(), ticket.getTrainNumber());
                ticket.setWithdrawalStatus(TrainWithdrawalStatus.WITHDRAWAL_PENDING);
                ticket = maintenanceRepository.save(ticket);
                try {
                    withdrawTrainFromSchedule(ticket.getTrainNumber(), ticket.getId());
                } catch (Exception e) {
                    log.error("Schedule withdrawal failed during auto-activation for ticket {} (train {}): {}. " +
                              "Keeping ticket SCHEDULED with WITHDRAWAL_FAILED for safe retry.",
                            ticket.getId(), ticket.getTrainNumber(), e.getMessage());
                    ticket.setTrainPulled(false);
                    ticket.setWithdrawalStatus(TrainWithdrawalStatus.WITHDRAWAL_FAILED);
                    ticket.setStatus(MaintenanceStatus.SCHEDULED);
                    ticket = maintenanceRepository.save(ticket);
                    continue;
                }
                Maintenance saved = completeWithdrawalAndPersist(ticket);
                syncFleetTrainStatus(saved, "IN_MAINTENANCE");
            } catch (Exception e) {
                log.error("Failed to auto-activate scheduled ticket {}: {}", ticket.getId(), e.getMessage());
            } finally {
                releaseActivationClaim(ticket);
            }
        }
    }

    private Maintenance tryClaimForActivation(Maintenance ticket) {
        if (ticket == null || ticket.getId() == null) {
            return null;
        }
        if (mongoTemplate != null) {
            Instant now = Instant.now();
            Instant staleCutoff = now.minusSeconds(activationClaimTtlSeconds);
            Query query = Query.query(new Criteria().andOperator(
                    Criteria.where("_id").is(ticket.getId()),
                    Criteria.where("status").is(MaintenanceStatus.SCHEDULED),
                    new Criteria().orOperator(
                            Criteria.where("activationClaimedAt").is(null),
                            Criteria.where("activationClaimedAt").lt(staleCutoff)
                    )
            ));
            Update update = new Update()
                    .set("activationClaimedAt", now)
                    .set("activationClaimOwner", instanceId);
            return mongoTemplate.findAndModify(
                    query, update, FindAndModifyOptions.options().returnNew(true), Maintenance.class);
        }
        return inMemoryClaims.add(ticket.getId()) ? ticket : null;
    }

    private void releaseActivationClaim(Maintenance ticket) {
        if (ticket == null || ticket.getId() == null) {
            return;
        }
        inMemoryClaims.remove(ticket.getId());
        if (mongoTemplate != null) {
            try {
                Query query = Query.query(Criteria.where("_id").is(ticket.getId())
                        .and("activationClaimOwner").is(instanceId));
                Update update = new Update()
                        .unset("activationClaimedAt")
                        .unset("activationClaimOwner");
                mongoTemplate.updateFirst(query, update, Maintenance.class);
            } catch (Exception e) {
                log.warn("Failed to release activation claim for ticket {}: {}", ticket.getId(), e.getMessage());
            }
        }
    }

    @Scheduled(fixedRate = 60000)
    public void retryPendingFleetStatusSync() {
        List<Maintenance> failedSyncs = maintenanceRepository.findByFleetStatusSyncFailedTrue();
        if (failedSyncs == null || failedSyncs.isEmpty()) {
            return;
        }
        for (Maintenance ticket : failedSyncs) {
            String target = ticket.getPendingFleetStatus();
            if (target == null || target.isBlank()) {
                continue;
            }
            if ((ticket.getStatus() == MaintenanceStatus.COMPLETED || ticket.getStatus() == MaintenanceStatus.CANCELLED)
                    && !"STANDBY".equalsIgnoreCase(target)) {
                log.info("Skipping obsolete pending Fleet status '{}' for {} ticket {}",
                        target, ticket.getStatus(), ticket.getId());
                ticket.setFleetStatusSyncFailed(false);
                ticket.setPendingFleetStatus(null);
                maintenanceRepository.save(ticket);
                continue;
            }
            if (ticket.getStatus() == MaintenanceStatus.IN_PROGRESS && "STANDBY".equalsIgnoreCase(target)) {
                log.info("Skipping obsolete pending STANDBY sync for IN_PROGRESS ticket {}", ticket.getId());
                ticket.setFleetStatusSyncFailed(false);
                ticket.setPendingFleetStatus(null);
                maintenanceRepository.save(ticket);
                continue;
            }
            syncFleetTrainStatus(ticket, target);
        }
    }

    @Override
    public MaintenanceResponse applyApproverDecision(String ticketId, String newStatus, String comments) {
        Maintenance ticket = maintenanceRepository.findById(ticketId).orElseThrow(() -> new TicketNotFoundException(ticketId));
        MaintenanceStatus target = MaintenanceStatus.fromString(newStatus);
        if (target != MaintenanceStatus.COMPLETED && target != MaintenanceStatus.IN_PROGRESS) {
            throw new InvalidRequestException("Approver decision must be COMPLETED or IN_PROGRESS. Received: " + newStatus);
        }
        MaintenanceStatus.assertValidTransition(ticket.getStatus(), target);
        ticket.setStatus(target);
        if (comments != null && !comments.isBlank()) { ticket.setApproverComments(comments); }
        if (target == MaintenanceStatus.COMPLETED) {
            Maintenance saved = maintenanceRepository.save(ticket);
            saved = syncFleetTrainStatus(saved, "STANDBY");
            log.info("CoF approved for ticket {} (train {}). Train returned to STANDBY (fleetSyncFailed={}).",
                    ticketId, saved.getTrainNumber(), saved.isFleetStatusSyncFailed());
            return mapToResponse(saved);
        } else {
            if (ticket.getCofDocumentStoredFileName() != null && !ticket.getCofDocumentStoredFileName().isBlank()) {
                try {
                    Files.deleteIfExists(uploadDir.resolve(ticket.getCofDocumentStoredFileName()));
                } catch (IOException e) {
                    log.warn("Failed to delete rejected CoF document {}: {}", ticket.getCofDocumentStoredFileName(), e.getMessage());
                }
            }
            ticket.setCofDocumentStoredFileName(null);
            ticket.setCofDocumentOriginalFileName(null);
            ticket.setCofSubmittedBy(null);
            ticket.setCofSubmittedByUserId(null);
            ticket.setCofSubmittedAt(null);
            Maintenance saved = maintenanceRepository.save(ticket);
            log.info("CoF rejected for ticket {} (train {}). Back to IN_PROGRESS.", ticketId, saved.getTrainNumber());
            return mapToResponse(saved);
        }
    }

    private void withdrawTrainFromSchedule(String trainId, String maintenanceTicketId) {
        try {
            Map<String, Object> payload = Map.of("trainId", trainId, "maintenanceTicketId", maintenanceTicketId, "emergency", true);
            loadBalancedRestClient.post()
                    .uri("http://schedule-service/api/v1/schedule/trips/withdraw-train")
                    .header("X-User-Id", SYSTEM_USER_ID).header("X-User-Role", SYSTEM_USER_ROLE)
                    .body(payload).retrieve().toBodilessEntity();
            log.info("Schedule-service withdrawal succeeded for train {} (ticket {})", trainId, maintenanceTicketId);
        } catch (Exception e) {
            log.error("Schedule-service withdrawal FAILED for train {} (ticket {}): {}", trainId, maintenanceTicketId, e.getMessage());
            throw new WithdrawalFailedException(maintenanceTicketId, trainId, e.getMessage());
        }
    }

    @Override
    public MaintenanceResponse submitCertificateOfFitness(String ticketId, CertificateOfFitnessRequest request, MultipartFile document) {
        Maintenance ticket = maintenanceRepository.findById(ticketId).orElseThrow(() -> new TicketNotFoundException(ticketId));
        if (ticket.getStatus() != MaintenanceStatus.IN_PROGRESS) {
            throw new InvalidRequestException("Certificate of Fitness can only be submitted for tickets in IN_PROGRESS status. Current status: " + ticket.getStatus());
        }
        if (document == null || document.isEmpty()) {
            throw new InvalidRequestException("A Certificate of Fitness document is required. Please attach a non-empty file.");
        }
        String engineer = (request != null && request.getEngineerName() != null && !request.getEngineerName().isBlank())
                ? request.getEngineerName() : "MaintenanceEngineer";
        String submitterUserId = currentUserId();
        if (mongoTemplate != null) {
            Query claimQuery = Query.query(Criteria.where("_id").is(ticketId)
                    .and("status").is(MaintenanceStatus.IN_PROGRESS));
            Update claimUpdate = new Update().set("status", MaintenanceStatus.PENDING_CLOSURE);
            Maintenance claimed = mongoTemplate.findAndModify(
                    claimQuery, claimUpdate, FindAndModifyOptions.options().returnNew(true), Maintenance.class);
            if (claimed == null) {
                throw new InvalidRequestException("Certificate of Fitness submission already in progress or ticket is no longer IN_PROGRESS.");
            }
            ticket = claimed;
        }
        String storedFileName;
        try {
            storedFileName = storeCofDocument(document, ticketId);
        } catch (RuntimeException storageEx) {
            ticket.setStatus(MaintenanceStatus.IN_PROGRESS);
            try {
                maintenanceRepository.save(ticket);
            } catch (Exception restoreEx) {
                storageEx.addSuppressed(restoreEx);
                log.error("Could not restore maintenance ticket {} to IN_PROGRESS after CoF storage failure.",
                        ticketId, restoreEx);
            }
            if (storageEx instanceof InvalidRequestException) {
                throw storageEx;
            }
            log.error("CoF document storage failed for ticket {} in directory {}.",
                    ticketId, uploadDir, storageEx);
            throw new IllegalStateException(
                    "Certificate document could not be stored; the ticket was returned to IN_PROGRESS where possible.",
                    storageEx);
        }
        Maintenance saved;
        try {
            ticket.setStatus(MaintenanceStatus.PENDING_CLOSURE);
            ticket.setCofSubmittedBy(engineer);
            ticket.setCofSubmittedByUserId(submitterUserId);
            ticket.setCofSubmittedAt(Instant.now());
            ticket.setCofDocumentStoredFileName(storedFileName);
            ticket.setCofDocumentOriginalFileName(document.getOriginalFilename());
            ticket.setApprovalSubmissionFailed(false);
            String idempotencyKey = "CERTIFICATE_OF_FITNESS:" + ticket.getId();
            ticket.setApprovalIdempotencyKey(idempotencyKey);
            saved = maintenanceRepository.save(ticket);
        } catch (Exception saveEx) {
            deleteCofFileQuietly(storedFileName);
            ticket.setStatus(MaintenanceStatus.IN_PROGRESS);
            ticket.setCofSubmittedBy(null);
            ticket.setCofSubmittedByUserId(null);
            ticket.setCofSubmittedAt(null);
            ticket.setCofDocumentStoredFileName(null);
            ticket.setCofDocumentOriginalFileName(null);
            ticket.setApprovalIdempotencyKey(null);
            try {
                maintenanceRepository.save(ticket);
            } catch (Exception restoreEx) {
                saveEx.addSuppressed(restoreEx);
            }
            throw saveEx;
        }
        String idempotencyKey = saved.getApprovalIdempotencyKey();
        String remarks = (request != null && request.getRemarks() != null) ? request.getRemarks() : "";
        String description = "Maintenance work completed by " + engineer + " for train " + saved.getTrainNumber() + ". Requesting operational clearance." + (!remarks.isBlank() ? " Notes: " + remarks : "");
        try {
            submitApprovalIdempotently(saved.getId(), "CERTIFICATE_OF_FITNESS",
                    "Certificate of Fitness (CoF): Train " + saved.getTrainNumber(),
                    description, submitterUserId != null ? submitterUserId : engineer, idempotencyKey);
            saved.setApprovalSubmitted(true);
            saved.setApprovalSubmissionFailed(false);
            saved = maintenanceRepository.save(saved);
        } catch (Exception e) {
            log.error("Approval task submission FAILED for ticket {} (train {}). Retry via POST /tickets/{}/retry-approval. Cause: {}",
                    saved.getId(), saved.getTrainNumber(), saved.getId(), e.getMessage());
            saved.setApprovalSubmissionFailed(true);
            saved = maintenanceRepository.save(saved);
        }
        sendMaintenanceNotification(
                "cof-submitted:" + saved.getId() + ":" + saved.getCofSubmittedAt().toEpochMilli(),
                "COF_SUBMITTED",
                "Certificate of Fitness submitted: " + saved.getTrainNumber(),
                "Your Certificate of Fitness for ticket " + saved.getId()
                        + " was submitted for approval. You will be notified when a decision is recorded.",
                submitterUserId, saved.getId());
        return mapToResponse(saved);
    }

    @Override
    public MaintenanceResponse retryApprovalSubmission(String ticketId) {
        Maintenance ticket = maintenanceRepository.findById(ticketId).orElseThrow(() -> new TicketNotFoundException(ticketId));
        if (ticket.getCofSubmittedAt() == null) {
            if (!ticket.isApprovalSubmissionFailed()) {
                throw new InvalidRequestException("Ticket " + ticketId + " does not have a pending maintenance-defect approval failure.");
            }
            String requestedBy = ticket.getApprovalRequestedByUserId();
            if (requestedBy == null || requestedBy.isBlank()) {
                requestedBy = currentUserId();
                ticket.setApprovalRequestedByUserId(requestedBy);
            }
            String idempotencyKey = "MAINTENANCE_DEFECT:" + ticket.getId();
            submitApprovalIdempotently(ticket.getId(), "MAINTENANCE_DEFECT",
                    "Maintenance defect: Train " + ticket.getTrainNumber(),
                    ticket.getDescription(), requestedBy, idempotencyKey);
            ticket.setApprovalIdempotencyKey(idempotencyKey);
            ticket.setApprovalSubmitted(true);
            ticket.setApprovalSubmissionFailed(false);
            Maintenance saved = maintenanceRepository.save(ticket);
            log.info("Maintenance-defect approval task confirmed for ticket {} (idempotencyKey={}).", ticketId, idempotencyKey);
            return mapToResponse(saved);
        }
        if (ticket.getStatus() != MaintenanceStatus.PENDING_CLOSURE) {
            throw new InvalidRequestException("Approval retry is only valid for PENDING_CLOSURE tickets. Current: " + ticket.getStatus());
        }
        if (!ticket.isApprovalSubmissionFailed()) {
            throw new InvalidRequestException("Ticket " + ticketId + " does not have a pending approval submission failure.");
        }
        String engineer = ticket.getCofSubmittedBy() != null ? ticket.getCofSubmittedBy() : "MaintenanceEngineer";
        String requestedBy = ticket.getCofSubmittedByUserId() != null
                ? ticket.getCofSubmittedByUserId() : engineer;
        String idempotencyKey = ticket.getApprovalIdempotencyKey() != null && !ticket.getApprovalIdempotencyKey().isBlank()
                ? ticket.getApprovalIdempotencyKey()
                : "CERTIFICATE_OF_FITNESS:" + ticket.getId();
        ticket.setApprovalIdempotencyKey(idempotencyKey);

        submitApprovalIdempotently(ticket.getId(), "CERTIFICATE_OF_FITNESS",
                "Certificate of Fitness (CoF): Train " + ticket.getTrainNumber(),
                "Retry: Maintenance work completed by " + engineer + " for train " + ticket.getTrainNumber() + ". Requesting operational clearance.",
                requestedBy, idempotencyKey);

        ticket.setApprovalSubmitted(true);
        ticket.setApprovalSubmissionFailed(false);
        Maintenance saved = maintenanceRepository.save(ticket);
        log.info("Approval task confirmed for ticket {} (idempotencyKey={}).", ticketId, idempotencyKey);
        return mapToResponse(saved);
    }

    @Override
    public MaintenanceResponse retryWithdrawal(String ticketId) {
        Maintenance ticket = maintenanceRepository.findById(ticketId).orElseThrow(() -> new TicketNotFoundException(ticketId));
        boolean retryable = ticket.getWithdrawalStatus() == TrainWithdrawalStatus.WITHDRAWAL_FAILED
                || (ticket.getWithdrawalStatus() == TrainWithdrawalStatus.WITHDRAWAL_PENDING && !ticket.isTrainPulled());
        if (!retryable) {
            throw new InvalidRequestException("Withdrawal retry is only valid for tickets with WITHDRAWAL_FAILED or pending unpulled status. Current: " + ticket.getWithdrawalStatus());
        }
        try {
            withdrawTrainFromSchedule(ticket.getTrainNumber(), ticket.getId());
            Maintenance saved = completeWithdrawalAndPersist(ticket);
            saved = syncFleetTrainStatus(saved, "IN_MAINTENANCE");
            return mapToResponse(saved);
        } catch (WithdrawalFailedException e) {
            ticket.setTrainPulled(false);
            ticket.setWithdrawalStatus(TrainWithdrawalStatus.WITHDRAWAL_FAILED);
            maintenanceRepository.save(ticket);
            throw e;
        }
    }

    private String storeCofDocument(MultipartFile document, String ticketId) {
        if (document.getSize() > maxCofFileSizeBytes) {
            throw new InvalidRequestException("CoF document exceeds maximum allowed size of " + maxCofFileSizeBytes + " bytes.");
        }
        String orig = document.getOriginalFilename();
        if (orig == null || !orig.contains(".")) {
            throw new InvalidRequestException("Invalid document extension. Allowed types are: .pdf, .png, .jpg, .jpeg.");
        }
        String ext = orig.substring(orig.lastIndexOf('.')).toLowerCase();
        if (!ALLOWED_COF_EXTENSIONS.contains(ext)) {
            throw new InvalidRequestException("Invalid document extension. Allowed types are: .pdf, .png, .jpg, .jpeg.");
        }
        validateCofContentAndSignature(document, ext);
        String stored = ticketId + "_" + UUID.randomUUID() + ext;
        Path target = uploadDir.resolve(stored);
        if (!target.normalize().startsWith(uploadDir)) {
            throw new InvalidRequestException("Invalid document filename.");
        }
        try {
            Files.createDirectories(uploadDir);
            Files.copy(document.getInputStream(), target);
            log.info("CoF document for ticket {} stored as {} in {}", ticketId, stored, uploadDir);
            return stored;
        } catch (IOException e) {
            throw new IllegalStateException(
                    "Failed to write the CoF document to upload directory " + uploadDir + ": " + e.getMessage(), e);
        }
    }

    private void validateCofContentAndSignature(MultipartFile document, String ext) {
        String contentType = document.getContentType();
        if (contentType != null && !contentType.isBlank()) {
            String ct = contentType.trim().toLowerCase(Locale.ROOT);
            boolean validMime = switch (ext) {
                case ".pdf" -> ct.equals("application/pdf");
                case ".png" -> ct.equals("image/png");
                case ".jpg", ".jpeg" -> ct.equals("image/jpeg") || ct.equals("image/jpg");
                default -> false;
            };
            if (!validMime) {
                throw new InvalidRequestException("CoF document content type '" + contentType + "' does not match extension '" + ext + "'.");
            }
        }
        byte[] header;
        try {
            header = document.getBytes();
        } catch (IOException e) {
            throw new InvalidRequestException("Failed to read CoF document bytes: " + e.getMessage());
        }
        boolean validSignature = switch (ext) {
            case ".pdf" -> header.length >= 4
                    && header[0] == '%' && header[1] == 'P' && header[2] == 'D' && header[3] == 'F';
            case ".png" -> header.length >= 4
                    && (header[0] & 0xFF) == 0x89 && header[1] == 'P' && header[2] == 'N' && header[3] == 'G';
            case ".jpg", ".jpeg" -> header.length >= 3
                    && (header[0] & 0xFF) == 0xFF && (header[1] & 0xFF) == 0xD8 && (header[2] & 0xFF) == 0xFF;
            default -> false;
        };
        if (!validSignature) {
            throw new InvalidRequestException("CoF document content does not match a valid " + ext + " file signature.");
        }
    }

    @Override
    public Resource getCofDocument(String ticketId) {
        Maintenance ticket = maintenanceRepository.findById(ticketId).orElseThrow(() -> new TicketNotFoundException(ticketId));
        String stored = ticket.getCofDocumentStoredFileName();
        if (stored == null || stored.isBlank()) { throw new InvalidRequestException("No CoF document has been stored for ticket " + ticketId + "."); }
        Path filePath = uploadDir.resolve(stored).normalize();
        if (!filePath.startsWith(uploadDir.normalize()) || !Files.isRegularFile(filePath)) {
            throw new InvalidRequestException("CoF document for ticket " + ticketId + " is unavailable.");
        }
        return new FileSystemResource(filePath);
    }

    private void ensureMaintenanceDefectApproval(Maintenance ticket) {
        if (ticket.getCofSubmittedAt() != null) {
            return;
        }
        String requestedBy = ticket.getApprovalRequestedByUserId();
        if (requestedBy == null || requestedBy.isBlank()) {
            requestedBy = currentUserId();
            ticket.setApprovalRequestedByUserId(requestedBy);
        }
        String idempotencyKey = "MAINTENANCE_DEFECT:" + ticket.getId();
        ticket.setApprovalIdempotencyKey(idempotencyKey);
        try {
            submitApprovalIdempotently(ticket.getId(), "MAINTENANCE_DEFECT",
                    "Maintenance defect: Train " + ticket.getTrainNumber(),
                    ticket.getDescription(), requestedBy, idempotencyKey);
            ticket.setApprovalSubmitted(true);
            ticket.setApprovalSubmissionFailed(false);
        } catch (Exception e) {
            ticket.setApprovalSubmitted(false);
            ticket.setApprovalSubmissionFailed(true);
            log.error("Maintenance defect approval submission FAILED for ticket {} (train {}). Retry via POST /tickets/{}/retry-approval. Cause: {}",
                    ticket.getId(), ticket.getTrainNumber(), ticket.getId(), e.getMessage(), e);
        }
        maintenanceRepository.save(ticket);
    }

    private void submitApprovalIdempotently(String targetId, String type, String title, String desc,
                                            String requestedBy, String idempotencyKey) {
        if (hasExistingPendingApprovalTask(targetId, type)) {
            log.info("Approval task for ticket {} ({}) already exists on approver-service; skipping duplicate submission.",
                    targetId, type);
            return;
        }
        doSubmitApprovalTask(targetId, type, title, desc, requestedBy, idempotencyKey);
    }

    @SuppressWarnings("unchecked")
    private boolean hasExistingPendingApprovalTask(String targetId, String requestType) {
        try {
            List<Map<String, Object>> pending = loadBalancedRestClient.get()
                    .uri("http://approver-service/api/approver/tasks/pending")
                    .header("X-User-Id", SYSTEM_USER_ID)
                    .header("X-User-Role", "SADA")
                    .retrieve()
                    .body(List.class);
            if (pending == null) {
                return false;
            }
            for (Map<String, Object> task : pending) {
                if (task == null) continue;
                Object entityId = task.get("targetEntityId");
                Object type = task.get("requestType");
                if (Objects.equals(targetId, entityId) && Objects.equals(requestType, type)) {
                    return true;
                }
            }
        } catch (Exception e) {
            log.debug("Could not pre-check pending approval tasks for {}: {}", targetId, e.getMessage());
        }
        return false;
    }

    private void doSubmitApprovalTask(String targetId, String type, String title, String desc,
                                      String requestedBy, String idempotencyKey) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("targetEntityId", targetId); payload.put("requestType", type);
        payload.put("title", title); payload.put("description", desc);
        payload.put("requestedBy", requestedBy != null ? requestedBy : "MaintenanceEngineer");
        loadBalancedRestClient.post().uri("http://approver-service/api/approver/tasks/submit")
                .header("X-User-Id", requestedBy != null && !requestedBy.isBlank() ? requestedBy : SYSTEM_USER_ID)
                .header("X-User-Role", "MDS")
                .header("Idempotency-Key", idempotencyKey)
                .body(payload).retrieve().toBodilessEntity();
        log.info("Submitted {} approval task to approver-service for ticket {} (idempotencyKey={})",
                type, targetId, idempotencyKey);
    }

    @Override
    public void markTrainPulled(String ticketId, String trainNumber) {
        Maintenance ticket = maintenanceRepository.findById(ticketId)
                .orElseThrow(() -> new TicketNotFoundException(ticketId));
        if (!ticket.getTrainNumber().equals(trainNumber)) {
            throw new InvalidRequestException("Ticket train number '" + ticket.getTrainNumber() + "' does not match provided train number '" + trainNumber + "'.");
        }
        if (ticket.isTrainPulled()) return;
        ticket.setTrainPulled(true);
        ticket.setWithdrawalStatus(TrainWithdrawalStatus.PULLED);
        ticket.setTrainPulledAt(Instant.now());
        maintenanceRepository.save(ticket);
    }

    @Override
    public List<MaintenanceResponse> getAllTickets() {
        return maintenanceRepository.findAll().stream().map(this::mapToResponse).collect(Collectors.toList());
    }

    @Override
    public MaintenanceResponse getTicketById(String ticketId) {
        return mapToResponse(maintenanceRepository.findById(ticketId).orElseThrow(() -> new TicketNotFoundException(ticketId)));
    }

    @Override
    public void deleteTicket(String ticketId) {
        Maintenance ticket = maintenanceRepository.findById(ticketId).orElseThrow(() -> new TicketNotFoundException(ticketId));
        MaintenanceStatus status = ticket.getStatus();
        if (status != MaintenanceStatus.OPEN) {
            throw new InvalidRequestException(
                    "Ticket " + ticketId + " cannot be deleted in state " + status
                            + ". Only an untouched OPEN ticket can be deleted; active and historical tickets must be retained.");
        }
        if (ticket.isTrainPulled()) {
            List<Maintenance> remaining = maintenanceRepository.findByTrainNumberIgnoreCase(ticket.getTrainNumber());
            boolean hasOtherUnresolved = remaining.stream()
                    .filter(m -> !Objects.equals(m.getId(), ticketId))
                    .anyMatch(m -> UNRESOLVED.contains(m.getStatus()));
            if (!hasOtherUnresolved) {
                boolean restored = updateFleetTrainStatus(ticket.getTrainNumber(), "STANDBY");
                if (!restored) {
                    ticket.setStatus(MaintenanceStatus.CANCELLED);
                    ticket.setFleetStatusSyncFailed(true);
                    ticket.setPendingFleetStatus("STANDBY");
                    ticket.setApproverComments("Ticket cancelled; pending Fleet STANDBY restoration.");
                    maintenanceRepository.save(ticket);
                    throw new DependentServiceUnavailableException(
                            "Cannot delete ticket " + ticketId + ": fleet-service failed to restore train "
                                    + ticket.getTrainNumber() + " to STANDBY. Ticket marked CANCELLED for retry.");
                }
            }
        }
        maintenanceRepository.deleteById(ticketId);
        log.info("Ticket {} (train {}, status {}) deleted.", ticketId, ticket.getTrainNumber(), status);
    }

    private void verifyTrainExistsOnFleet(String trainId) {
        try {
            loadBalancedRestClient.get().uri("http://fleet-service/api/v1/fleet/{trainId}", trainId)
                    .header("X-User-Id", SYSTEM_USER_ID).header("X-User-Role", SYSTEM_USER_ROLE)
                    .retrieve().toBodilessEntity();
        } catch (HttpClientErrorException.NotFound e) {
            throw new InvalidRequestException("Train '" + trainId + "' does not exist on fleet-service.");
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            log.error("Fleet-service authentication/authorization failure verifying train {}: {}", trainId, e.getMessage());
            throw new DependentServiceUnavailableException(
                    "Unable to verify train '" + trainId + "' on fleet-service due to authentication error (" + e.getStatusCode() + ").");
        } catch (Exception e) {
            log.error("Fleet-service unreachable during train verification for {}: {}", trainId, e.getMessage());
            throw new DependentServiceUnavailableException(
                    "Unable to verify train '" + trainId + "' because fleet-service is unavailable: " + e.getMessage());
        }
    }

    private void deleteCofFileQuietly(String storedFileName) {
        if (storedFileName == null || storedFileName.isBlank()) {
            return;
        }
        try {
            Files.deleteIfExists(uploadDir.resolve(storedFileName));
        } catch (IOException e) {
            log.warn("Failed to clean up CoF document {}: {}", storedFileName, e.getMessage());
        }
    }

    private Maintenance syncFleetTrainStatus(Maintenance ticket, String targetStatus) {
        if ("STANDBY".equalsIgnoreCase(targetStatus)) {
            List<Maintenance> allForTrain = maintenanceRepository.findByTrainNumberIgnoreCase(ticket.getTrainNumber());
            boolean hasOtherUnresolved = allForTrain.stream()
                    .filter(m -> !Objects.equals(m.getId(), ticket.getId()))
                    .anyMatch(m -> UNRESOLVED.contains(m.getStatus()));
            if (hasOtherUnresolved) {
                log.info("Keeping train {} in maintenance because another unresolved ticket exists (skipping STANDBY sync for {}).",
                        ticket.getTrainNumber(), ticket.getId());
                if (ticket.isFleetStatusSyncFailed() || ticket.getPendingFleetStatus() != null) {
                    ticket.setFleetStatusSyncFailed(false);
                    ticket.setPendingFleetStatus(null);
                    return maintenanceRepository.save(ticket);
                }
                return ticket;
            }
        }
        boolean synced = updateFleetTrainStatus(ticket.getTrainNumber(), targetStatus);
        if (synced) {
            if (ticket.isFleetStatusSyncFailed() || ticket.getPendingFleetStatus() != null) {
                ticket.setFleetStatusSyncFailed(false);
                ticket.setPendingFleetStatus(null);
                return maintenanceRepository.save(ticket);
            }
            return ticket;
        }
        ticket.setFleetStatusSyncFailed(true);
        ticket.setPendingFleetStatus(targetStatus);
        return maintenanceRepository.save(ticket);
    }

    private boolean updateFleetTrainStatus(String trainNumber, String status) {
        try {
            loadBalancedRestClient.put().uri("http://fleet-service/api/v1/fleet/{trainId}/status", trainNumber)
                    .header("X-User-Id", SYSTEM_USER_ID).header("X-User-Role", SYSTEM_USER_ROLE)
                    .body(Map.of("status", status)).retrieve().toBodilessEntity();
            log.info("Updated train {} status to {} on fleet-service", trainNumber, status);
            return true;
        } catch (Exception e) {
            log.error("Failed to set train {} to {} on fleet-service (will mark for retry): {}",
                    trainNumber, status, e.getMessage());
            return false;
        }
    }

    private String currentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || authentication.getPrincipal() == null) {
            return null;
        }
        String userId = String.valueOf(authentication.getPrincipal()).trim();
        return userId.isBlank() || "anonymousUser".equalsIgnoreCase(userId) ? null : userId;
    }

    private void sendMaintenanceNotification(String eventId, String eventType, String title,
                                             String message, String recipientUserId, String referenceId) {
        if (recipientUserId == null || recipientUserId.isBlank()) {
            log.warn("Skipping maintenance notification {} because the MDS user ID is unavailable.", eventId);
            return;
        }
        Map<String, Object> payload = new HashMap<>();
        payload.put("eventId", eventId);
        payload.put("eventType", eventType);
        payload.put("title", title);
        payload.put("message", message);
        payload.put("recipientUserId", recipientUserId);
        payload.put("referenceId", referenceId);
        try {
            loadBalancedRestClient.post()
                    .uri("http://alert-service/api/v1/alerts/events")
                    .header("X-User-Id", SYSTEM_USER_ID)
                    .header("X-User-Role", SYSTEM_USER_ROLE)
                    .body(payload)
                    .retrieve()
                    .toBodilessEntity();
        } catch (RuntimeException notificationFailure) {
            log.warn("Could not deliver maintenance notification {} to Alert Service: {}",
                    eventId, notificationFailure.getMessage());
        }
    }

    private MaintenanceResponse mapToResponse(Maintenance m) {
        MaintenanceResponse res = new MaintenanceResponse();
        res.setId(m.getId()); res.setTrainNumber(m.getTrainNumber());
        res.setDescription(m.getDescription()); res.setRepairType(m.getRepairType());
        res.setPlannedMaintenanceDate(m.getPlannedMaintenanceDate());
        res.setStatus(m.getStatus()); res.setCreatedBy(m.getCreatedBy());
        res.setApproverComments(m.getApproverComments()); res.setCreatedAt(m.getCreatedAt());
        res.setTrainPulled(m.isTrainPulled()); res.setWithdrawalStatus(m.getWithdrawalStatus());
        res.setTrainPulledAt(m.getTrainPulledAt()); res.setCofSubmittedBy(m.getCofSubmittedBy());
        res.setCofSubmittedAt(m.getCofSubmittedAt()); res.setCofDocumentOriginalFileName(m.getCofDocumentOriginalFileName());
        res.setApprovalSubmissionFailed(m.isApprovalSubmissionFailed());
        res.setApprovalSubmitted(m.isApprovalSubmitted());
        res.setFleetStatusSyncFailed(m.isFleetStatusSyncFailed());
        res.setPendingFleetStatus(m.getPendingFleetStatus());
        if (m.getCofDocumentStoredFileName() != null && !m.getCofDocumentStoredFileName().isBlank()) {
            res.setCofDocumentUrl("/api/v1/maintenance/tickets/" + m.getId() + "/certificate-of-fitness/document");
        }
        return res;
    }
}