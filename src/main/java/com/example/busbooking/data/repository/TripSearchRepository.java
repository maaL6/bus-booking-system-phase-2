package com.example.busbooking.data.repository;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;

public interface TripSearchRepository {
    /** dateStart và dateEnd cùng null hoặc cùng khác null; ném IllegalArgumentException nếu lệch. */
    Page<TripSearchRow> searchBookable(Long originId, Long destinationId,
            LocalDateTime dateStart, LocalDateTime dateEnd,
            LocalDateTime departsAfter, Pageable pageable);
}
