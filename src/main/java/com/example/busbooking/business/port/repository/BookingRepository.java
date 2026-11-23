package com.example.busbooking.business.port.repository;

import com.example.busbooking.business.paging.PageQuery;
import com.example.busbooking.business.paging.PageResult;

import com.example.busbooking.domain.model.Booking;

import java.util.List;
import java.util.Optional;

public interface BookingRepository {
    long countConfirmedSeats(Long tripId);
    /** Newest first (booked time, then id). */
    PageResult<Booking> findForAdmin(Long userId, Long tripId, com.example.busbooking.domain.enums.BookingStatus status,
                                     PageQuery page);
    Booking save(Booking booking);
    Optional<Booking> findById(Long bookingId);
    Optional<Booking> findByIdForUpdate(Long bookingId);
    /** Newest first (booked time, then id). */
    PageResult<Booking> findByUserId(Long userId, PageQuery page);
    Booking updateStatus(Long bookingId, com.example.busbooking.domain.enums.BookingStatus status);
}
