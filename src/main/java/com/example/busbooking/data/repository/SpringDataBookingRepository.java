package com.example.busbooking.data.repository;

import com.example.busbooking.data.entity.BookingEntity;
import com.example.busbooking.domain.enums.BookingStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;
import java.util.List;
import java.util.Optional;

public interface SpringDataBookingRepository extends JpaRepository<BookingEntity, Long> {
    // Literal status, not a bind parameter: the SQL then carries status = 'CONFIRMED', so the partial
    // index idx_bookings_trip_confirmed applies without relying on PostgreSQL choosing a custom plan.
    @Query("""
        SELECT COALESCE(SUM(b.quantity), 0) FROM BookingEntity b
        WHERE b.tripId = :tripId
          AND b.status = com.example.busbooking.domain.enums.BookingStatus.CONFIRMED
        """)
    long countSeats(@Param("tripId") Long tripId);

    @Query(value = """
        SELECT b FROM BookingEntity b
        WHERE (:skipUser = true OR b.userId = :userId)
          AND (:skipTrip = true OR b.tripId = :tripId)
          AND (:skipStatus = true OR b.status = :status)
        ORDER BY b.bookedAt DESC, b.id DESC
        """, countQuery = """
        SELECT count(b) FROM BookingEntity b
        WHERE (:skipUser = true OR b.userId = :userId)
          AND (:skipTrip = true OR b.tripId = :tripId)
          AND (:skipStatus = true OR b.status = :status)
        """)
    Page<BookingEntity> findForAdmin(Long userId, Long tripId, BookingStatus status,
                                     boolean skipUser, boolean skipTrip, boolean skipStatus, Pageable pageable);
    Optional<BookingEntity> findByIdAndUserId(Long id, Long userId);
    Page<BookingEntity> findAllByUserIdOrderByBookedAtDescIdDesc(Long userId, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT b FROM BookingEntity b WHERE b.id = :id")
    Optional<BookingEntity> findByIdForUpdate(@Param("id") Long id);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE BookingEntity b SET b.status = :status WHERE b.id = :id")
    int updateStatus(@Param("id") Long id, @Param("status") BookingStatus status);
}
