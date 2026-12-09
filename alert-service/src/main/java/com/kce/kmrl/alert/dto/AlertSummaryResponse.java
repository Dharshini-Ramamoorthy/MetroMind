package com.kce.kmrl.alert.dto;
public class AlertSummaryResponse {
 private int totalActive,unreadCount;
 public AlertSummaryResponse(){}
 public AlertSummaryResponse(int count){totalActive=count;unreadCount=count;}
 public int getTotalActive(){return totalActive;} public int getUnreadCount(){return unreadCount;}
}