package com.example.busbooking.business.port.repository;

import java.util.Optional;

public interface BookingIdempotencyRepository {
    record Entry(String requestHash, Long bookingId) { }

    /** INSERT ... ON CONFLICT DO NOTHING; true nếu chèn được. Chờ transaction đang giữ cùng khóa. */
    boolean tryRegister(Long userId, String key, String requestHash);

    Optional<Entry> find(Long userId, String key);

    void attachBooking(Long userId, String key, Long bookingId);
}
