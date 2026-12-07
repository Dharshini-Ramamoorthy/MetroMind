package com.kce.kmrl.fleet.repository;

import com.kce.kmrl.fleet.model.AuditLedgerEntry;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

@Repository
public interface AuditLedgerRepository extends MongoRepository<AuditLedgerEntry, String> {

    Page<AuditLedgerEntry> findAllByOrderByTimestampDesc(Pageable pageable);
}
