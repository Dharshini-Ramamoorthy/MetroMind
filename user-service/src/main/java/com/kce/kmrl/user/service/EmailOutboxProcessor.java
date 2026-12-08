package com.kce.kmrl.user.service;

import com.kce.kmrl.user.entity.EmailOutbox;
import com.kce.kmrl.user.entity.EmailOutboxStatus;
import com.kce.kmrl.user.repository.EmailOutboxRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Map;

@Service
public class EmailOutboxProcessor {

    private static final Logger log = LoggerFactory.getLogger(EmailOutboxProcessor.class);

    private final EmailOutboxRepository repository;
    private final EmailOutboxCrypto crypto;
    private final EmailService emailService;

    public EmailOutboxProcessor(EmailOutboxRepository repository,
                                EmailOutboxCrypto crypto,
                                EmailService emailService) {
        this.repository = repository;
        this.crypto = crypto;
        this.emailService = emailService;
    }

    @Transactional
    public void processOne(Long id) {
        EmailOutbox item = repository.findByIdForUpdate(id).orElse(null);
        if (item == null || (item.getStatus() != EmailOutboxStatus.PENDING
                && item.getStatus() != EmailOutboxStatus.RETRY)
                || item.getNextAttemptAt().isAfter(LocalDateTime.now())) {
            return;
        }

        item.setAttempts(item.getAttempts() + 1);
        try {
            Map<String, String> payload = crypto.decrypt(item.getEncryptedPayload());
            String recipient = item.getRecipient();
            switch (item.getTemplateType()) {
                case "RESET_PASSWORD" ->
                        emailService.sendResetPasswordEmail(recipient, payload.get("resetUrl"));
                case "REGISTRATION_SUBMITTED" ->
                        emailService.sendRegistrationSubmittedEmail(recipient, payload.get("username"));
                case "REGISTRATION_APPROVED" ->
                        emailService.sendRegistrationApprovedEmail(recipient, payload.get("username"), payload.get("loginUrl"));
                case "REGISTRATION_REJECTED" ->
                        emailService.sendRegistrationRejectedEmail(recipient, payload.get("username"), payload.get("reason"));
                default -> throw new IllegalStateException("Unknown email outbox template: " + item.getTemplateType());
            }
            item.setStatus(EmailOutboxStatus.SENT);
            item.setSentAt(LocalDateTime.now());
            item.setLastError(null);
        } catch (Exception e) {
            item.setStatus(EmailOutboxStatus.RETRY);
            long delayMinutes = Math.min(60L, 1L << Math.min(item.getAttempts() - 1, 6));
            item.setNextAttemptAt(LocalDateTime.now().plusMinutes(delayMinutes));
            String error = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
            item.setLastError(error.length() > 1000 ? error.substring(0, 1000) : error);
            log.warn("Email outbox item {} failed on attempt {}; retrying in {} minute(s)",
                    id, item.getAttempts(), delayMinutes);
        }
        repository.save(item);
    }
}
