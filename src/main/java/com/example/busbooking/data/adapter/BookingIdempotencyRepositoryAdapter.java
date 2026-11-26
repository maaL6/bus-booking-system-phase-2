package com.example.busbooking.data.adapter;

import com.example.busbooking.business.port.repository.BookingIdempotencyRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

@Component
public class BookingIdempotencyRepositoryAdapter implements BookingIdempotencyRepository {

    @PersistenceContext
    private EntityManager entityManager;

    // Must run inside the booking transaction. If another transaction holds an uncommitted row for the same
    // (user_id, idem_key), PostgreSQL blocks this INSERT until that transaction ends: on commit it inserts
    // nothing (returns false), on rollback it inserts this row (returns true).
    @Override
    public boolean tryRegister(Long userId, String key, String requestHash) {
        return entityManager.createNativeQuery("""
                INSERT INTO booking_idempotency (user_id, idem_key, request_hash)
                VALUES (:userId, :key, :hash)
                ON CONFLICT (user_id, idem_key) DO NOTHING
                """)
                .setParameter("userId", userId)
                .setParameter("key", key)
                .setParameter("hash", requestHash)
                .executeUpdate() == 1;
    }

    // A new statement under READ COMMITTED, so it sees the row the conflicting transaction committed.
    @Override
    public Optional<Entry> find(Long userId, String key) {
        List<?> rows = entityManager.createNativeQuery("""
                SELECT request_hash, booking_id FROM booking_idempotency
                 WHERE user_id = :userId AND idem_key = :key
                """)
                .setParameter("userId", userId)
                .setParameter("key", key)
                .getResultList();
        return rows.stream().findFirst().map(Object[].class::cast)
                .map(row -> new Entry((String) row[0], row[1] == null ? null : ((Number) row[1]).longValue()));
    }

    @Override
    public void attachBooking(Long userId, String key, Long bookingId) {
        entityManager.createNativeQuery("""
                UPDATE booking_idempotency SET booking_id = :bookingId
                 WHERE user_id = :userId AND idem_key = :key
                """)
                .setParameter("bookingId", bookingId)
                .setParameter("userId", userId)
                .setParameter("key", key)
                .executeUpdate();
    }
}
