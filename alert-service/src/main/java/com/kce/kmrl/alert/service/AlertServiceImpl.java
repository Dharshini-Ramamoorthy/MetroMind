package com.kce.kmrl.alert.service;
import com.kce.kmrl.alert.dto.*;
import com.kce.kmrl.alert.entity.Alert;
import com.kce.kmrl.alert.entity.Severity;
import com.kce.kmrl.alert.exception.AlertNotFoundException;
import com.kce.kmrl.alert.repository.AlertRepository;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.List;
@Service
public class AlertServiceImpl implements AlertService {
 private static final ZoneId IST=ZoneId.of("Asia/Kolkata");
 private final AlertRepository repository;
 public AlertServiceImpl(AlertRepository repository){this.repository=repository;}
 public List<AlertResponse> getNotifications(String role,String userId){return repository.findAllByOrderByCreatedAtDesc().stream().filter(n->visible(n,role,userId)).map(AlertResponse::from).toList();}
 public AlertSummaryResponse getSummary(String role,String userId){int count=(int)repository.findAllByOrderByCreatedAtDesc().stream().filter(n->visible(n,role,userId)&&!n.isRead()).count();return new AlertSummaryResponse(count);}
 public AlertResponse createNotification(NotificationEventRequest req){
  if(blank(req.getRecipientUserId())&&blank(req.getRecipientRole()))throw new IllegalArgumentException("A notification recipient user or role is required.");
  Alert n=new Alert();n.setId(req.getEventId().trim());n.setEventType(req.getEventType().trim().toUpperCase());n.setTitle(req.getTitle().trim());n.setSubtitle(req.getMessage());
  n.setTargetUserId(clean(req.getRecipientUserId()));n.setTargetRoles(blank(req.getRecipientRole())?List.of():List.of(normalize(req.getRecipientRole())));
  n.setReferenceId(clean(req.getReferenceId()));n.setSeverity(Severity.SEV1);n.setCreatedAt(Instant.now());n.setTime(LocalTime.now(IST).format(DateTimeFormatter.ofPattern("HH:mm")));n.setRead(false);
  try{return AlertResponse.from(repository.insert(n));}catch(DuplicateKeyException ex){return AlertResponse.from(repository.findById(n.getId()).orElseThrow(()->ex));}
 }
 public AlertResponse markAsRead(String id,String role,String userId){Alert n=repository.findById(id).filter(a->visible(a,role,userId)).orElseThrow(()->new AlertNotFoundException(id));if(!n.isRead()){n.setRead(true);repository.save(n);}return AlertResponse.from(n);}
 private boolean visible(Alert n,String role,String userId){if(!blank(n.getTargetUserId()))return n.getTargetUserId().equals(userId);return !blank(role)&&n.getTargetRoles()!=null&&n.getTargetRoles().stream().anyMatch(r->r.equalsIgnoreCase(normalize(role)));}
 private String normalize(String v){return v==null?"":v.replace("ROLE_","").trim().toUpperCase();}
 private boolean blank(String v){return v==null||v.isBlank();}
 private String clean(String v){return blank(v)?null:v.trim();}
}