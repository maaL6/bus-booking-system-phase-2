package com.example.busbooking.domain.exception;

/**
 * Thrown when an internal bulkhead or capacity guard refuses work so the request fails fast with
 * HTTP 503 instead of queuing indefinitely or starving unrelated endpoints.
 */
public class ServiceBusyException extends RuntimeException {
    private final String bulkhead;

    public ServiceBusyException(String bulkhead) {
        super("Service is busy; retry shortly");
        this.bulkhead = bulkhead;
    }

    public String getBulkhead() {
        return bulkhead;
    }
}
