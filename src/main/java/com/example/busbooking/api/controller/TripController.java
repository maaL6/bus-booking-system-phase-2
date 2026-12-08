package com.example.busbooking.api.controller;

import com.example.busbooking.api.dto.common.PageResponse;
import com.example.busbooking.business.paging.PageQuery;
import com.example.busbooking.cache.AppCacheClient;
import io.swagger.v3.oas.annotations.Operation;
import com.example.busbooking.api.dto.trip.TripResponse;
import com.example.busbooking.api.mapper.TripDtoMapper;
import com.example.busbooking.business.service.TripService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;

@RestController
@RequestMapping("/api/trips")
public class TripController {

    private final TripService tripService;
    private final TripDtoMapper tripDtoMapper;
    private final AppCacheClient cache;

    public TripController(
            TripService tripService,
            TripDtoMapper tripDtoMapper) {
        this(tripService, tripDtoMapper, AppCacheClient.noop());
    }

    @Autowired
    public TripController(
            TripService tripService,
            TripDtoMapper tripDtoMapper,
            AppCacheClient cache) {
        this.tripService = tripService;
        this.tripDtoMapper = tripDtoMapper;
        this.cache = cache;
    }

    @GetMapping
    @Operation(summary = "Search scheduled trips that are still open for booking",
            description = "Ordered by departure time. Pages are zero-based; size 1-100 (default 20).")
    public ResponseEntity<PageResponse<TripResponse>> searchTrips(
            @RequestParam(required = false) Long originId,
            @RequestParam(required = false) Long destinationId,
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
            LocalDate departureDate,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer size) {

        PageQuery query = PageQuery.of(page, size);
        return ResponseEntity.ok(cache.searchTrips(
                originId,
                destinationId,
                departureDate,
                query.page(),
                query.size(),
                () -> PageResponse.of(
                        tripService.searchTrips(originId, destinationId, departureDate, query),
                        tripDtoMapper::toResponse)));
    }

    @GetMapping("/{tripId}")
    public ResponseEntity<TripResponse> getTripById(
            @PathVariable Long tripId) {

        return ResponseEntity.ok(
                cache.getTripById(tripId, () -> tripDtoMapper.toResponse(tripService.getTripById(tripId)))
        );
    }
}
