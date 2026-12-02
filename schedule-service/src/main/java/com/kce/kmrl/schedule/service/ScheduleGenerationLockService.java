package com.kce.kmrl.schedule.service;

import com.mongodb.client.result.DeleteResult;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.index.Index;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Distributed schedule-generation lock backed by MongoDB.
 *
 * <p>By default ({@code schedule.generation-lock.allow-local-fallback=false}), if MongoDB
 * is unreachable, {@link #tryLock(String, String)} throws {@link IllegalStateException}
 * instead of silently falling back to a local JVM lock, preventing uncoordinated concurrent
 * generation across multiple service instances.
 *
 * <p>Expired lock documents ({@code expiresAt < now}) are proactively evicted before insert
 * so a crashed holder does not block generation while waiting for MongoDB's background TTL
 * monitor. Long-running generation can call {@link #renewLock(String, String)}.
 */
@Service
public class ScheduleGenerationLockService {

    private static final Logger log = LoggerFactory.getLogger(ScheduleGenerationLockService.class);

    static final String LOCK_COLLECTION = "schedule_generation_locks";

    @Value("${schedule.generation-lock.ttl-seconds:120}")
    private int lockTtlSeconds;

    @Value("${schedule.generation-lock.allow-local-fallback:false}")
    private boolean allowLocalFallback;

    private final MongoTemplate mongoTemplate;
    private final ConcurrentHashMap<String, ReentrantLock> localLocks = new ConcurrentHashMap<>();

    public ScheduleGenerationLockService(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    @PostConstruct
    public void ensureTtlIndex() {
        try {
            mongoTemplate.indexOps(LOCK_COLLECTION)
                    .ensureIndex(new Index("expiresAt", Sort.Direction.ASC).expire(0));
            log.debug("TTL index on {}.expiresAt confirmed.", LOCK_COLLECTION);
        } catch (Exception e) {
            log.warn("Could not ensure TTL index on {}: {} — distributed locking may leave stale documents.",
                    LOCK_COLLECTION, e.getMessage());
        }
    }

    public int getLockTtlSeconds() {
        return lockTtlSeconds;
    }

    public boolean tryLock(String serviceDate, String holderId) {
        Instant now = Instant.now();
        try {
            // Reclaim any already-expired lock proactively before MongoDB's background TTL thread runs.
            Query expiredQuery = Query.query(
                    Criteria.where("serviceDate").is(serviceDate)
                            .and("expiresAt").lt(now)
            );
            mongoTemplate.remove(expiredQuery, LOCK_COLLECTION);

            LockDocument doc = new LockDocument();
            doc.setServiceDate(serviceDate);
            doc.setHolderId(holderId);
            doc.setAcquiredAt(now);
            doc.setExpiresAt(now.plusSeconds(lockTtlSeconds));

            mongoTemplate.insert(doc, LOCK_COLLECTION);
            log.debug("Acquired distributed lock for {} (holder={}).", serviceDate, holderId);
            return true;
        } catch (org.springframework.dao.DuplicateKeyException e) {
            log.info("Distributed lock for {} already held by another instance; skipping.", serviceDate);
            return false;
        } catch (Exception e) {
            if (allowLocalFallback) {
                log.warn("MongoDB lock unavailable for {} ({}); using explicitly enabled local fallback.",
                        serviceDate, e.getMessage());
                ReentrantLock local = localLocks.computeIfAbsent(serviceDate, k -> new ReentrantLock());
                return local.tryLock();
            }
            throw new IllegalStateException(
                    "Distributed schedule generation lock unavailable for " + serviceDate + ": " + e.getMessage(), e);
        }
    }

    /**
     * Extends the TTL of an active lock owned by {@code holderId}.
     */
    public boolean renewLock(String serviceDate, String holderId) {
        try {
            Query q = Query.query(
                    Criteria.where("serviceDate").is(serviceDate)
                            .and("holderId").is(holderId)
            );
            Update u = new Update().set("expiresAt", Instant.now().plusSeconds(lockTtlSeconds));
            return mongoTemplate.updateFirst(q, u, LOCK_COLLECTION).getModifiedCount() > 0;
        } catch (Exception e) {
            log.warn("Failed to renew distributed lock for {}: {}", serviceDate, e.getMessage());
            return false;
        }
    }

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
                log.info("Lock for {} not found on release (holder={}) — likely already expired.", serviceDate, holderId);
            }
        } catch (Exception e) {
            log.warn("Failed to release distributed lock for {}: {}", serviceDate, e.getMessage());
        } finally {
            ReentrantLock local = localLocks.get(serviceDate);
            if (local != null && local.isHeldByCurrentThread()) {
                local.unlock();
            }
        }
    }

    @org.springframework.data.mongodb.core.mapping.Document(collection = LOCK_COLLECTION)
    @org.springframework.data.mongodb.core.index.CompoundIndex(
            name = "serviceDate_unique", def = "{'serviceDate': 1}", unique = true)
    public static class LockDocument {

        @org.springframework.data.annotation.Id
        private String id;
        private String serviceDate;
        private String holderId;
        private Instant acquiredAt;
        private Instant expiresAt;

        public String getId()                  { return id; }
        public void   setId(String id)          { this.id = id; }
        public String getServiceDate()          { return serviceDate; }
        public void   setServiceDate(String d)  { this.serviceDate = d; }
        public String getHolderId()             { return holderId; }
        public void   setHolderId(String h)     { this.holderId = h; }
        public Instant getAcquiredAt()          { return acquiredAt; }
        public void    setAcquiredAt(Instant t) { this.acquiredAt = t; }
        public Instant getExpiresAt()           { return expiresAt; }
        public void    setExpiresAt(Instant t)  { this.expiresAt = t; }
    }
}
