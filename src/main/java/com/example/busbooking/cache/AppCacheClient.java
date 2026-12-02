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

    void afterCommitInvalidateTrip(Long tripId);

    void afterCommitInvalidatePrincipal(Long userId);

    static AppCacheClient noop() {
        return NoOpAppCacheClient.INSTANCE;
    }
}
