package com.kce.kmrl.alert.dto;
import jakarta.validation.constraints.NotBlank;
public class NotificationEventRequest {
 @NotBlank private String eventId; @NotBlank private String eventType; @NotBlank private String title;
 private String message,recipientUserId,recipientRole,referenceId;
 public String getEventId(){return eventId;} public void setEventId(String v){eventId=v;}
 public String getEventType(){return eventType;} public void setEventType(String v){eventType=v;}
 public String getTitle(){return title;} public void setTitle(String v){title=v;}
 public String getMessage(){return message;} public void setMessage(String v){message=v;}
 public String getRecipientUserId(){return recipientUserId;} public void setRecipientUserId(String v){recipientUserId=v;}
 public String getRecipientRole(){return recipientRole;} public void setRecipientRole(String v){recipientRole=v;}
 public String getReferenceId(){return referenceId;} public void setReferenceId(String v){referenceId=v;}
}