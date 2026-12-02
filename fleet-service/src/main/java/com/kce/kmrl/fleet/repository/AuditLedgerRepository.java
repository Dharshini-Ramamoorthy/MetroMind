package com.kce.kmrl.fleet.repository;

import com.kce.kmrl.fleet.model.AuditLedgerEntry;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface AuditLedgerRepository extends MongoRepository<AuditLedgerEntry, String> {
}
