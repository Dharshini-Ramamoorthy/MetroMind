package com.kce.kmrl.alert.dto;
import com.kce.kmrl.alert.entity.Alert;
import java.time.Instant;
public class AlertResponse {
 private String id,time,severity,title,subtitle,eventType,referenceId; private Instant createdAt; private boolean read;
 public static AlertResponse from(Alert a){AlertResponse r=new AlertResponse();r.id=a.getId();r.time=a.getTime();r.severity=a.getSeverity()==null?"sev1":a.getSeverity().name().toLowerCase();r.title=a.getTitle();r.subtitle=a.getSubtitle();r.createdAt=a.getCreatedAt();r.eventType=a.getEventType();r.referenceId=a.getReferenceId();r.read=a.isRead();return r;}
 public String getId(){return id;} public String getTime(){return time;} public String getSeverity(){return severity;}
 public String getTitle(){return title;} public String getSubtitle(){return subtitle;} public Instant getCreatedAt(){return createdAt;}
 public String getEventType(){return eventType;} public String getReferenceId(){return referenceId;} public boolean isRead(){return read;}
}