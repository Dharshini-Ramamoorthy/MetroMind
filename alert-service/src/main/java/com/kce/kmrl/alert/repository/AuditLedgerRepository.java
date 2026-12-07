package com.kce.kmrl.alert.repository;

import com.kce.kmrl.alert.entity.AuditLedgerEntry;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

@Repository
public interface AuditLedgerRepository extends MongoRepository<AuditLedgerEntry, String> {

    List<AuditLedgerEntry> findAllByOrderByResolvedAtDesc();

    Page<AuditLedgerEntry> findAllByOrderByResolvedAtDesc(Pageable pageable);
    List<AuditLedgerEntry> findByAction(String action);
}
