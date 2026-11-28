package com.example.busbooking.gateway.error;

import java.time.Instant;

/** Same shape as the backend's {@code ErrorResponse}, so clients cannot tell which tier answered. */
public record GatewayErrorResponse(Instant timestamp, int status, String error, String message, String path) { }
