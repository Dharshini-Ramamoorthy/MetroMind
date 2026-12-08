package com.kce.kmrl.user.service;

import com.kce.kmrl.user.entity.EmailOutbox;
import com.kce.kmrl.user.entity.EmailOutboxStatus;
import com.kce.kmrl.user.repository.EmailOutboxRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

@Component
public class EmailOutboxDispatcher {

    private static final Logger log = LoggerFactory.getLogger(EmailOutboxDispatcher.class);
    private final EmailOutboxRepository repository;
    private final EmailOutboxProcessor processor;

    public EmailOutboxDispatcher(EmailOutboxRepository repository, EmailOutboxProcessor processor) {
        this.repository = repository;
        this.processor = processor;
    }

    @Scheduled(fixedDelayString = "${app.email-outbox.poll-interval-ms:5000}")
    public void dispatchDueEmails() {
        List<Long> dueIds = repository.findTop20ByStatusInAndNextAttemptAtLessThanEqualOrderByCreatedAtAsc(
                        List.of(EmailOutboxStatus.PENDING, EmailOutboxStatus.RETRY), LocalDateTime.now())
                .stream().map(EmailOutbox::getId).toList();
        for (Long id : dueIds) {
            try {
                processor.processOne(id);
            } catch (Exception e) {
                log.error("Email outbox item {} could not be processed: {}", id, e.getMessage(), e);
            }
        }
    }
}
