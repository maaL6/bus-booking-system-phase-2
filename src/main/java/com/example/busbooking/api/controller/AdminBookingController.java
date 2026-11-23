package com.example.busbooking.api.controller;

import com.example.busbooking.api.dto.common.PageResponse;
import com.example.busbooking.business.paging.PageQuery;
import com.example.busbooking.api.dto.booking.BookingResponse;
import com.example.busbooking.api.mapper.BookingDtoMapper;
import com.example.busbooking.business.service.BookingService;
import com.example.busbooking.domain.enums.BookingStatus;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController
@RequestMapping("/api/admin/bookings")
@SecurityRequirement(name = "bearerAuth")
public class AdminBookingController {
    private final BookingService service;
    private final BookingDtoMapper mapper;

    public AdminBookingController(BookingService service, BookingDtoMapper mapper) {
        this.service = service;
        this.mapper = mapper;
    }

    @GetMapping
    @Operation(summary = "List bookings across all users with optional filters",
            description = "Newest first. Pages are zero-based; size 1-100 (default 20).")
    public PageResponse<BookingResponse> list(@RequestParam(required = false) Long userId,
                                              @RequestParam(required = false) Long tripId,
                                              @RequestParam(required = false) BookingStatus status,
                                              @RequestParam(required = false) Integer page,
                                              @RequestParam(required = false) Integer size) {
        return PageResponse.of(service.listForAdmin(userId, tripId, status, PageQuery.of(page, size)),
                mapper::toResponse);
    }
}
