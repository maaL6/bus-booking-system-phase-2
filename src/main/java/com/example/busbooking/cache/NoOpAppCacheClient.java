package com.example.busbooking.cache;

import com.example.busbooking.api.dto.common.PageResponse;
import com.example.busbooking.api.dto.location.LocationResponse;
import com.example.busbooking.api.dto.trip.TripResponse;
import com.example.busbooking.security.AuthenticatedPrincipal;

import java.time.LocalDate;
import java.util.List;
import java.util.function.Supplier;

enum NoOpAppCacheClient implements AppCacheClient {
    INSTANCE;

    @Override
    public List<LocationResponse> getLocations(String normalizedQuery, Supplier<List<LocationResponse>> loader) {
        return loader.get();
    }

    @Override
    public TripResponse getTripById(Long tripId, Supplier<TripResponse> loader) {
        return loader.get();
    }

    @Override
    public PageResponse<TripResponse> searchTrips(
            Long originId,
            Long destinationId,
            LocalDate departureDate,
            int page,
            int size,
            Supplier<PageResponse<TripResponse>> loader) {
        return loader.get();
    }

    @Override
    public AuthenticatedPrincipal loadPrincipal(Long userId, Supplier<AuthenticatedPrincipal> loader) {
        return loader.get();
    }

    @Override
    public void afterCommitInvalidateLocations() {
    }

    @Override
    public void afterCommitInvalidateCatalog() {
    }

    @Override
    public void afterCommitInvalidateTrip(Long tripId) {
    }

    @Override
    public void afterCommitInvalidateTripSeats(Long tripId) {
    }

    @Override
    public void afterCommitInvalidatePrincipal(Long userId) {
    }
}
