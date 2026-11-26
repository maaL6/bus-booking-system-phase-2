package com.example.busbooking.data.repository;

import com.example.busbooking.domain.enums.TripStatus;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** Flat projection of one bookable trip with the route and vehicle details the search shows. */
public record TripSearchRow(Long id, Long routeId, Long vehicleId,
        LocalDateTime departureTime, LocalDateTime arrivalTime, BigDecimal price,
        int availableSeats, TripStatus status,
        String origin, String destination, int estimatedDurationMinutes,
        String vehicleType, int seatCapacity, String operatorName) { }
