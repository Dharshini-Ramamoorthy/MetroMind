package com.kce.kmrl.schedule.exception;

public class DependentServiceUnavailableException extends RuntimeException {
    public DependentServiceUnavailableException(String message) {
        super(message);
    }
}
