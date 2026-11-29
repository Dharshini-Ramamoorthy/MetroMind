package com.kce.kmrl.schedule.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import com.mongodb.client.result.DeleteResult;
import jakarta.annotation.PostConstruct;

import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Distributed schedule-generation lock backed by MongoDB.
 *
 * <p>Design goals:
 * <ul>
 *   <li>Serialises concurrent schedule-generation requests for the same date
 *       even when multiple schedule-service instances are running.</li>
 *   <li>Falls back gracefully to in-process {@link ReentrantLock} if the
 *       MongoDB write fails (keeps single-instance deployments working).</li>
 *   <li>Every lock document has a TTL so a crashed holder releases
 *       automatically — the TTL index is created at startup.</li>
 *   <li>Lock acquisition is non-blocking: the caller gets {@code false}
 *       immediately if another holder owns the lock. Callers that need to
 *       wait should retry with their own backoff.</li>
 * </ul>
 *
 * <p><strong>Limitation:</strong> MongoDB-backed locking adds latency and
 * depends on a healthy MongoDB connection. It does NOT provide strict mutual
 * exclusion under all split-brain scenarios (clock skew, network partition).
 * For the current single-datacenter KMRL deployment this is an acceptable
 * trade-off: the in-memory per-date lock already protects within one instance,
 * and this layer protects across instances without introducing extra
 * infrastructure (Redis, ZooKeeper, etc.).
 *
 * <p>Collection: {@code schedule_generation_locks}
 * Index: {@code expiresAt} with {@code expireAfterSeconds=0} (MongoDB TTL).
 */
@Service
public class ScheduleGenerationLockService {

    private static final Logger log = LoggerFactory.getLogger(ScheduleGenerationLockService.class);

    /** MongoDB collection name. */
    static final String LOCK_COLLECTION = "schedule_generation_locks";

    /** Lock TTL — if the holder crashes, MongoDB removes the document after this. */
    @Value("${schedule.generation-lock.ttl-seconds:120}")
    private int lockTtlSeconds;

    private final MongoTemplate mongoTemplate;

    // In-process fallback: one lock per serviceDate, used when Mongo is unavailable.
    private final ConcurrentHashMap<String, ReentrantLock> localLocks = new ConcurrentHashMap<>();

    public ScheduleGenerationLockService(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    /**
     * Create the TTL index on startup. Safe to call repeatedly — MongoDB
     * is idempotent for index creation when the definition is identical.
     */
    @PostConstruct
    public void ensureTtlIndex() {
        try {
            mongoTemplate.indexOps(LOCK_COLLECTION)
                    .ensureIndex(new Index("expiresAt", org.springframework.data.domain.Sort.Direction.ASC)
                            .expire(0));
            log.debug("TTL index on {}.expiresAt confirmed.", LOCK_COLLECTION);
        } catch (Exception e) {
            log.warn("Could not ensure TTL index on {}: {} — distributed locking may leave stale documents.",
                    LOCK_COLLECTION, e.getMessage());
        }
    }

    /**
     * Attempt to acquire the distributed lock for {@code serviceDate}.
     *
     * @param serviceDate  the date being locked (yyyy-MM-dd)
     * @param holderId     a unique string identifying this instance + thread
     *                     (used for safe release and debugging)
     * @return {@code true} if the lock was acquired; {@code false} if
     *         another holder already owns it
     */
    public boolean tryLock(String serviceDate, String holderId) {
        try {
            LockDocument doc = new LockDocument();
            doc.setServiceDate(serviceDate);
            doc.setHolderId(holderId);
            doc.setAcquiredAt(Instant.now());
            doc.setExpiresAt(Instant.now().plusSeconds(lockTtlSeconds));

            mongoTemplate.insert(doc, LOCK_COLLECTION);
            log.debug("Acquired distributed lock for {} (holder={}).", serviceDate, holderId);
            return true;
        } catch (org.springframework.dao.DuplicateKeyException e) {
            // Another instance holds the lock.
            log.info("Distributed lock for {} already held by another instance; skipping.", serviceDate);
            return false;
        } catch (Exception e) {
            // MongoDB unavailable — fall back to in-process lock.
            log.warn("MongoDB lock unavailable for {}: {} — using in-process fallback.", serviceDate, e.getMessage());
            ReentrantLock local = localLocks.computeIfAbsent(serviceDate, k -> new ReentrantLock());
            return local.tryLock();
        }
    }

    /**
     * Release the distributed lock for {@code serviceDate} only if
     * {@code holderId} matches the recorded holder (safe release).
     */
    public void unlock(String serviceDate, String holderId) {
        try {
            Query q = Query.query(
                    Criteria.where("serviceDate").is(serviceDate)
                            .and("holderId").is(holderId)
            );
            DeleteResult result = mongoTemplate.remove(q, LOCK_COLLECTION);
            if (result.getDeletedCount() > 0) {
                log.debug("Released distributed lock for {} (holder={}).", serviceDate, holderId);
            } else {
                // Lock expired and was already removed by MongoDB TTL, or never acquired.
                log.info("Lock for {} not found on release (holder={}) — likely already expired.", serviceDate, holderId);
            }
        } catch (Exception e) {
            log.warn("Failed to release distributed lock for {}: {}", serviceDate, e.getMessage());
        } finally {
            // Also release any in-process fallback lock held by this thread.
            ReentrantLock local = localLocks.get(serviceDate);
            if (local != null && local.isHeldByCurrentThread()) {
                local.unlock();
            }
        }
    }

    // ---------------------------------------------------------------------------
    // Lock document POJO
    // ---------------------------------------------------------------------------

    /**
     * MongoDB document representing one held lock.
     * The unique index on {@code serviceDate} enforces mutual exclusion.
     */
    @org.springframework.data.mongodb.core.mapping.Document(collection = LOCK_COLLECTION)
    @org.springframework.data.mongodb.core.index.CompoundIndex(
            name = "serviceDate_unique", def = "{'serviceDate': 1}", unique = true)
    public static class LockDocument {

        @org.springframework.data.annotation.Id
        private String id;

        private String serviceDate;
        private String holderId;
        private Instant acquiredAt;
        private Instant expiresAt;   // TTL field — MongoDB removes the doc when expiresAt < now

        public String getId()                     { return id; }
        public void   setId(String id)             { this.id = id; }
        public String getServiceDate()             { return serviceDate; }
        public void   setServiceDate(String d)     { this.serviceDate = d; }
        public String getHolderId()                { return holderId; }
        public void   setHolderId(String h)        { this.holderId = h; }
        public Instant getAcquiredAt()             { return acquiredAt; }
        public void    setAcquiredAt(Instant t)    { this.acquiredAt = t; }
        public Instant getExpiresAt()              { return expiresAt; }
        public void    setExpiresAt(Instant t)     { this.expiresAt = t; }
    }
}
