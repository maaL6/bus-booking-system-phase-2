package com.example.busbooking.business.service;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Objects;

/**
 * Decides which trips are still open for booking.
 *
 * <p>Trip departure times are stored as local time of the business time zone (no offset), so "now"
 * is computed in that zone rather than from the JVM default zone. A trip is open only while its
 * departure is strictly after {@code now + cutoff}; search and booking share this rule so a trip that
 * is listed can also be booked.
 */
public final class BookingWindow {

    private final Clock clock;
    private final ZoneId zone;
    private final Duration cutoff;

    public BookingWindow(Clock clock, ZoneId zone, Duration cutoff) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.zone = Objects.requireNonNull(zone, "zone");
        this.cutoff = Objects.requireNonNull(cutoff, "cutoff");
        if (cutoff.isNegative()) {
            throw new IllegalArgumentException("Booking cutoff must not be negative");
        }
    }

    /** Current local date-time in the business time zone. */
    public LocalDateTime now() {
        return LocalDateTime.now(clock.withZone(zone));
    }

    /** Trips must depart strictly after this instant to be listed or booked. */
    public LocalDateTime earliestBookableDeparture(LocalDateTime now) {
        return now.plus(cutoff);
    }

    public boolean isOpen(LocalDateTime departureTime, LocalDateTime now) {
        return departureTime != null && departureTime.isAfter(earliestBookableDeparture(now));
    }
}
