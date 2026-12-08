package com.kce.kmrl.user.service;

import com.kce.kmrl.user.entity.EmailOutbox;
import com.kce.kmrl.user.entity.EmailOutboxStatus;
import com.kce.kmrl.user.repository.EmailOutboxRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Map;

@Service
public class EmailOutboxService {

    private final EmailOutboxRepository repository;
    private final EmailOutboxCrypto crypto;

    public EmailOutboxService(EmailOutboxRepository repository, EmailOutboxCrypto crypto) {
        this.repository = repository;
        this.crypto = crypto;
    }

    @Transactional
    public void enqueueResetPassword(String recipient, String resetUrl) {
        enqueue("RESET_PASSWORD", recipient, Map.of("resetUrl", resetUrl));
    }

    @Transactional
    public void enqueueRegistrationSubmitted(String recipient, String username) {
        enqueue("REGISTRATION_SUBMITTED", recipient, Map.of("username", username));
    }

    @Transactional
    public void enqueueRegistrationApproved(String recipient, String username, String loginUrl) {
        enqueue("REGISTRATION_APPROVED", recipient,
                Map.of("username", username, "loginUrl", loginUrl));
    }

    @Transactional
    public void enqueueRegistrationRejected(String recipient, String username, String reason) {
        enqueue("REGISTRATION_REJECTED", recipient,
                Map.of("username", username, "reason", reason == null ? "" : reason));
    }

    private void enqueue(String type, String recipient, Map<String, String> payload) {
        EmailOutbox item = new EmailOutbox();
        item.setRecipient(recipient);
        item.setTemplateType(type);
        item.setEncryptedPayload(crypto.encrypt(payload));
        item.setStatus(EmailOutboxStatus.PENDING);
        item.setAttempts(0);
        item.setCreatedAt(LocalDateTime.now());
        item.setNextAttemptAt(item.getCreatedAt());
        repository.save(item);
    }
}
