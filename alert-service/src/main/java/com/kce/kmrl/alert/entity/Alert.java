package com.kce.kmrl.alert.entity;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;
import java.time.Instant;
import java.util.List;
@Document(collection = "notifications")
public class Alert {
 @Id private String id; private String time; private Severity severity; private String title; private String subtitle;
 private Instant createdAt; private List<String> targetRoles; private String targetUserId; private String eventType;
 private String referenceId; private boolean read;
 public String getId(){return id;} public void setId(String v){id=v;}
 public String getTime(){return time;} public void setTime(String v){time=v;}
 public Severity getSeverity(){return severity;} public void setSeverity(Severity v){severity=v;}
 public String getTitle(){return title;} public void setTitle(String v){title=v;}
 public String getSubtitle(){return subtitle;} public void setSubtitle(String v){subtitle=v;}
 public Instant getCreatedAt(){return createdAt;} public void setCreatedAt(Instant v){createdAt=v;}
 public List<String> getTargetRoles(){return targetRoles;} public void setTargetRoles(List<String> v){targetRoles=v;}
 public String getTargetUserId(){return targetUserId;} public void setTargetUserId(String v){targetUserId=v;}
 public String getEventType(){return eventType;} public void setEventType(String v){eventType=v;}
 public String getReferenceId(){return referenceId;} public void setReferenceId(String v){referenceId=v;}
 public boolean isRead(){return read;} public void setRead(boolean v){read=v;}
}