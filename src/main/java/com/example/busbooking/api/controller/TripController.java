package com.example.busbooking.api.controller;

import com.example.busbooking.api.dto.common.PageResponse;
import com.example.busbooking.business.paging.PageQuery;
import io.swagger.v3.oas.annotations.Operation;
import com.example.busbooking.api.dto.trip.TripResponse;
import com.example.busbooking.api.mapper.TripDtoMapper;
import com.example.busbooking.business.service.TripService;
import com.example.busbooking.domain.model.Trip;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

@RestController
@RequestMapping("/api/trips")
public class TripController {

    private final TripService tripService;
    private final TripDtoMapper tripDtoMapper;

    public TripController(
            TripService tripService,
            TripDtoMapper tripDtoMapper) {
        this.tripService = tripService;
        this.tripDtoMapper = tripDtoMapper;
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

        return ResponseEntity.ok(PageResponse.of(
                tripService.searchTrips(originId, destinationId, departureDate, PageQuery.of(page, size)),
                tripDtoMapper::toResponse));
    }

    @GetMapping("/{tripId}")
    public ResponseEntity<TripResponse> getTripById(
            @PathVariable Long tripId) {

        Trip trip = tripService.getTripById(tripId);

        return ResponseEntity.ok(
                tripDtoMapper.toResponse(trip)
        );
    }
}
