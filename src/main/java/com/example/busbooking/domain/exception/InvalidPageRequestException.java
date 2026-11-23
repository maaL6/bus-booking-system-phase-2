package com.example.busbooking.domain.exception;

public class InvalidPageRequestException extends BusinessException {
    private final String field;

    public InvalidPageRequestException(String field, String message) {
        super(message);
        this.field = field;
    }

    public String getField() { return field; }
}
