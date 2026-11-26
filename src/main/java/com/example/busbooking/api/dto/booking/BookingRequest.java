package com.example.busbooking.api.dto.booking;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record BookingRequest(
        @NotNull Long tripId,
        @NotBlank @Size(min = 1, max = 100) String passengerName,
        @NotBlank @Pattern(regexp = "^\\+?[0-9]{8,15}$") String passengerPhone,
        @Min(1) @Max(100) int quantity
) {
}
