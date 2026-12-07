package com.kce.kmrl.fleet.controller;

import com.kce.kmrl.fleet.model.AuditLedgerEntry;
import com.kce.kmrl.fleet.service.FleetService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.data.domain.Page;


@RestController
@RequestMapping("/api/v1/ledger")
public class LedgerController {

    private final FleetService service;

    public LedgerController(FleetService service) {
        this.service = service;
    }

    @PreAuthorize("hasAnyRole('ADMIN','SADA','MDS')")
    @GetMapping
    public ResponseEntity<Page<AuditLedgerEntry>> getLedger(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        return ResponseEntity.ok(service.getAuditLedger(page, size));
    }
}
