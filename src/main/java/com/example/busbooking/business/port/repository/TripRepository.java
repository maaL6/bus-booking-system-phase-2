package com.example.busbooking.business.port.repository;

import com.example.busbooking.domain.model.Trip;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface TripRepository {
    List<Trip> findForAdmin(Long routeId, com.example.busbooking.domain.enums.TripStatus status, LocalDate departureDate);

    Trip save(Trip trip);

    /**
     * SCHEDULED trips departing strictly after {@code departsAfter}, optionally filtered by
     * origin, destination and departure date.
     */
    List<Trip> searchBookable(
            Long originId,
            Long destinationId,
            LocalDate departureDate,
            LocalDateTime departsAfter
    );

    Optional<Trip> findById(Long tripId);

    Optional<Trip> findByIdForUpdate(Long tripId);

    boolean updateAvailableSeats(Long tripId, int seatDelta);
}
