package com.kce.kmrl.alert.service;
import com.kce.kmrl.alert.dto.*;
import java.util.List;
public interface AlertService {
 List<AlertResponse> getNotifications(String role,String userId);
 AlertSummaryResponse getSummary(String role,String userId);
 AlertResponse createNotification(NotificationEventRequest request);
 AlertResponse markAsRead(String id,String role,String userId);
}