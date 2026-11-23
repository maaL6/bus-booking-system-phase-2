package com.example.busbooking.business;

import com.example.busbooking.business.service.BookingWindow;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BookingWindowTest {

    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");
    // 2026-10-20 01:00 UTC = 2026-10-20 08:00 in Vietnam (UTC+7).
    private static final Clock UTC_CLOCK = Clock.fixed(Instant.parse("2026-10-20T01:00:00Z"), ZoneOffset.UTC);
    private static final LocalDateTime VIETNAM_NOW = LocalDateTime.of(2026, 10, 20, 8, 0);

    @Test
    void nowUsesBusinessTimeZoneRegardlessOfClockZone() {
        BookingWindow window = new BookingWindow(UTC_CLOCK, VIETNAM, Duration.ZERO);

        assertThat(window.now()).isEqualTo(VIETNAM_NOW);
    }

    @Test
    void withoutCutoffOnlyTripsDepartingAfterNowAreOpen() {
        BookingWindow window = new BookingWindow(UTC_CLOCK, VIETNAM, Duration.ZERO);

        assertThat(window.earliestBookableDeparture(VIETNAM_NOW)).isEqualTo(VIETNAM_NOW);
        assertThat(window.isOpen(VIETNAM_NOW.minusMinutes(1), VIETNAM_NOW)).isFalse();
        assertThat(window.isOpen(VIETNAM_NOW, VIETNAM_NOW)).isFalse();
        assertThat(window.isOpen(VIETNAM_NOW.plusSeconds(1), VIETNAM_NOW)).isTrue();
    }

    @Test
    void cutoffClosesBookingBeforeDeparture() {
        BookingWindow window = new BookingWindow(UTC_CLOCK, VIETNAM, Duration.ofMinutes(30));

        assertThat(window.earliestBookableDeparture(VIETNAM_NOW)).isEqualTo(VIETNAM_NOW.plusMinutes(30));
        assertThat(window.isOpen(VIETNAM_NOW.plusMinutes(29), VIETNAM_NOW)).isFalse();
        assertThat(window.isOpen(VIETNAM_NOW.plusMinutes(30), VIETNAM_NOW)).isFalse();
        assertThat(window.isOpen(VIETNAM_NOW.plusMinutes(31), VIETNAM_NOW)).isTrue();
    }

    @Test
    void missingDepartureIsNeverOpen() {
        BookingWindow window = new BookingWindow(UTC_CLOCK, VIETNAM, Duration.ZERO);

        assertThat(window.isOpen(null, VIETNAM_NOW)).isFalse();
    }

    @Test
    void rejectsInvalidConfiguration() {
        assertThatThrownBy(() -> new BookingWindow(UTC_CLOCK, VIETNAM, Duration.ofMinutes(-1)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BookingWindow(null, VIETNAM, Duration.ZERO))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new BookingWindow(UTC_CLOCK, null, Duration.ZERO))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new BookingWindow(UTC_CLOCK, VIETNAM, null))
                .isInstanceOf(NullPointerException.class);
    }
}
