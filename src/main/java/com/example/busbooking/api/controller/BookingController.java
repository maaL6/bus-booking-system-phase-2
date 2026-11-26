package com.example.busbooking.api.controller;

import com.example.busbooking.api.dto.common.PageResponse;
import com.example.busbooking.business.paging.PageQuery;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import com.example.busbooking.api.dto.booking.*;
import com.example.busbooking.api.mapper.BookingDtoMapper;
import com.example.busbooking.business.service.BookingService;
import com.example.busbooking.domain.exception.ForbiddenOperationException;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;

import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController
@RequestMapping("/api")
@SecurityRequirement(name = "bearerAuth")
public class BookingController {
    private final BookingService bookingService;
    private final BookingDtoMapper mapper;

    public BookingController(BookingService bookingService, BookingDtoMapper mapper) {
        this.bookingService = bookingService;
        this.mapper = mapper;
    }

    @PostMapping("/bookings")
    @Operation(summary = "Book seats on a trip",
            description = "With an Idempotency-Key, repeating the same request returns the booking created first "
                    + "(201, current status); reusing the key with a different request is rejected with 422.")
    public ResponseEntity<BookingResponse> create(@Valid @RequestBody BookingRequest request,
                                                   @Parameter(description = "Optional; 1-64 characters of letters, digits, '-' or '_'. "
                                                           + "Scoped to the authenticated user.")
                                                   @RequestHeader(value = "Idempotency-Key", required = false)
                                                   String idempotencyKey,
                                                   Authentication authentication) {
        Long userId = userId(authentication);
        return ResponseEntity.status(201).body(mapper.toResponse(bookingService.create(
                userId, request.tripId(), request.passengerName(), request.passengerPhone(), request.quantity(),
                idempotencyKey)));
    }

    @GetMapping("/bookings/{bookingId}")
    public BookingResponse get(@PathVariable Long bookingId, Authentication authentication) {
        Long userId = userId(authentication);
        return mapper.toResponse(bookingService.get(userId, isAdmin(authentication), bookingId));
    }

    @DeleteMapping("/bookings/{bookingId}")
    public BookingResponse cancel(@PathVariable Long bookingId, Authentication authentication) {
        Long userId = userId(authentication);
        return mapper.toResponse(bookingService.cancel(userId, isAdmin(authentication), bookingId));
    }

    @GetMapping("/users/me/bookings")
    @Operation(summary = "Your bookings, newest first",
            description = "Pages are zero-based; size 1-100 (default 20).")
    public PageResponse<BookingHistoryResponse> history(@RequestParam(required = false) Integer page,
                                                        @RequestParam(required = false) Integer size,
                                                        Authentication authentication) {
        return PageResponse.of(bookingService.history(userId(authentication), PageQuery.of(page, size)),
                mapper::toHistoryResponse);
    }

    private Long userId(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new ForbiddenOperationException("Authentication is required");
        }
        try {
            return Long.valueOf(authentication.getName());
        } catch (NumberFormatException ex) {
            throw new ForbiddenOperationException("Authenticated principal must contain a numeric user id");
        }
    }

    private boolean isAdmin(Authentication authentication) {
        return authentication.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()) || "ADMIN".equals(a.getAuthority())
                        || "ROLE_SUPER_ADMIN".equals(a.getAuthority()) || "SUPER_ADMIN".equals(a.getAuthority()));
    }
}
