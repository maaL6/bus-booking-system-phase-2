package com.example.busbooking.cache;

import com.example.busbooking.api.dto.common.PageResponse;
import com.example.busbooking.api.dto.location.LocationResponse;
import com.example.busbooking.api.dto.trip.TripResponse;
import com.example.busbooking.security.AuthenticatedPrincipal;

import java.time.LocalDate;
import java.util.List;
import java.util.function.Supplier;

/**
 * Cache-aside boundary for read DTOs and authenticated principals, with fail-open reads and
 * {@code AFTER_COMMIT} invalidations.
 */
public interface AppCacheClient {

    List<LocationResponse> getLocations(String normalizedQuery, Supplier<List<LocationResponse>> loader);

    TripResponse getTripById(Long tripId, Supplier<TripResponse> loader);

    PageResponse<TripResponse> searchTrips(
            Long originId,
            Long destinationId,
            LocalDate departureDate,
            int page,
            int size,
            Supplier<PageResponse<TripResponse>> loader);

    AuthenticatedPrincipal loadPrincipal(Long userId, Supplier<AuthenticatedPrincipal> loader);

    void afterCommitInvalidateLocations();

    void afterCommitInvalidateCatalog();

    /**
     * Full invalidation of one trip: bumps the trip's own version key, deletes its detail entry and also
     * bumps the global search version ({@code app:ver:trips}), so every cached search page is dropped.
     * Use it when the trip's listing attributes change (admin save).
     */
    void afterCommitInvalidateTrip(Long tripId);

    /**
     * Seat-count-only invalidation after a reservation or release: bumps the trip's own version key and
     * deletes its detail entry, but does not touch the global search version.
     *
     * <p>Trade-off: cached search pages are tagged only with the global version, so the seat counts
     * they show can be stale for up to the search TTL ({@code app.cache.trip-search-ttl}, 15 s by
     * default). Search results do not filter on seats (only status and departure time), so nothing else
     * changes. The trip detail stays fresh, and the booking decision never relies on cached data: it is
     * made by the conditional UPDATE in PostgreSQL. In exchange, booking traffic no longer sends every
     * concurrent search to the database.
     */
    void afterCommitInvalidateTripSeats(Long tripId);

    void afterCommitInvalidatePrincipal(Long userId);

    static AppCacheClient noop() {
        return NoOpAppCacheClient.INSTANCE;
    }
}
