package com.kce.kmrl.alert.service;

import com.kce.kmrl.alert.dto.AlertResponse;
import com.kce.kmrl.alert.dto.AlertSummaryResponse;
import com.kce.kmrl.alert.dto.NotificationEventRequest;
import com.kce.kmrl.alert.entity.Alert;
import com.kce.kmrl.alert.entity.Severity;
import com.kce.kmrl.alert.exception.AlertNotFoundException;
import com.kce.kmrl.alert.repository.AlertRepository;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class AlertServiceImpl implements AlertService {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm");

    private final AlertRepository repository;

    public AlertServiceImpl(AlertRepository repository) {
        this.repository = repository;
    }

    @Override
    public List<AlertResponse> getNotifications(String role, String userId) {
        return findVisibleNotifications(role, userId).stream()
                .map(AlertResponse::from)
                .toList();
    }

    @Override
    public AlertSummaryResponse getSummary(String role, String userId) {
        int unreadCount = (int) findVisibleNotifications(role, userId).stream()
                .filter(notification -> !notification.isRead())
                .count();
        return new AlertSummaryResponse(unreadCount);
    }

    @Override
    public AlertResponse createNotification(NotificationEventRequest request) {
        if (isBlank(request.getRecipientUserId()) && isBlank(request.getRecipientRole())) {
            throw new IllegalArgumentException("A notification recipient user or role is required.");
        }

        Alert notification = new Alert();
        notification.setId(request.getEventId().trim());
        notification.setEventType(request.getEventType().trim().toUpperCase());
        notification.setTitle(request.getTitle().trim());
        notification.setSubtitle(clean(request.getMessage()));
        notification.setTargetUserId(clean(request.getRecipientUserId()));
        notification.setTargetRoles(isBlank(request.getRecipientRole())
                ? List.of()
                : List.of(normalizeRole(request.getRecipientRole())));
        notification.setReferenceId(clean(request.getReferenceId()));
        notification.setSeverity(Severity.SEV1);
        notification.setCreatedAt(Instant.now());
        notification.setTime(LocalTime.now(IST).format(TIME_FORMAT));
        notification.setRead(false);

        try {
            return AlertResponse.from(repository.insert(notification));
        } catch (DuplicateKeyException duplicateEvent) {
            Alert existing = repository.findById(notification.getId()).orElseThrow(() -> duplicateEvent);
            return AlertResponse.from(existing);
        }
    }

    @Override
    public AlertResponse markAsRead(String id, String role, String userId) {
        Alert notification = repository.findById(id)
                .filter(item -> isVisible(item, role, userId))
                .orElseThrow(() -> new AlertNotFoundException(id));

        if (!notification.isRead()) {
            notification.setRead(true);
            notification = repository.save(notification);
        }

        return AlertResponse.from(notification);
    }

    private List<Alert> findVisibleNotifications(String role, String userId) {
        Map<String, Alert> notifications = new LinkedHashMap<>();

        if (!isBlank(userId)) {
            repository.findByTargetUserIdOrderByCreatedAtDesc(userId)
                    .forEach(item -> notifications.put(item.getId(), item));
        }

        if (!isBlank(role)) {
            repository.findByTargetRolesContainingOrderByCreatedAtDesc(normalizeRole(role))
                    .forEach(item -> notifications.put(item.getId(), item));
        }

        List<Alert> result = new ArrayList<>(notifications.values());
        result.removeIf(notification -> !isVisible(notification, role, userId));
        result.sort(Comparator.comparing(Alert::getCreatedAt,
                Comparator.nullsLast(Comparator.reverseOrder())));
        return result;
    }

    private boolean isVisible(Alert notification, String role, String userId) {
        if (!isBlank(notification.getTargetUserId())) {
            return notification.getTargetUserId().equals(userId);
        }

        return !isBlank(role)
                && notification.getTargetRoles() != null
                && notification.getTargetRoles().stream()
                .anyMatch(targetRole -> targetRole.equalsIgnoreCase(normalizeRole(role)));
    }

    private String normalizeRole(String role) {
        return role == null ? "" : role.replace("ROLE_", "").trim().toUpperCase();
    }

    private boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private String clean(String value) {
        return isBlank(value) ? null : value.trim();
    }
}