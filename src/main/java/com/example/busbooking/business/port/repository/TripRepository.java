package com.example.busbooking.business.port.repository;

import com.example.busbooking.business.paging.PageQuery;
import com.example.busbooking.business.paging.PageResult;
import com.example.busbooking.domain.model.Trip;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface TripRepository {
    /** Trips in every state, ordered by departure time then id. */
    PageResult<Trip> findForAdmin(Long routeId, com.example.busbooking.domain.enums.TripStatus status,
                                  LocalDate departureDate, PageQuery page);

    Trip save(Trip trip);

    /**
     * SCHEDULED trips departing strictly after {@code departsAfter}, optionally filtered by
     * origin, destination and departure date; ordered by departure time then id.
     */
    PageResult<Trip> searchBookable(
            Long originId,
            Long destinationId,
            LocalDate departureDate,
            LocalDateTime departsAfter,
            PageQuery page
    );

    Optional<Trip> findById(Long tripId);

    Optional<Trip> findByIdForUpdate(Long tripId);

    /** Trừ ghế nếu chuyến SCHEDULED, đủ ghế và khởi hành sau departsAfter. Trả giá vé khi giữ được. */
    Optional<BigDecimal> reserveSeats(Long tripId, int quantity, LocalDateTime departsAfter);

    /** Cộng trả ghế nếu không vượt sức chứa của xe. */
    boolean releaseSeats(Long tripId, int quantity);
}
