
package com.example.busbooking.business;

import com.example.busbooking.business.paging.PageResult;
import com.example.busbooking.business.paging.PageQuery;
import com.example.busbooking.business.port.repository.TripRepository;
import com.example.busbooking.business.service.BookingWindow;
import com.example.busbooking.business.service.TripService;
import com.example.busbooking.domain.exception.ResourceNotFoundException;
import com.example.busbooking.domain.model.Trip;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TripServiceTest {

    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");
    // 2026-10-20 01:00 UTC = 08:00 in Vietnam.
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-20T01:00:00Z"), ZoneOffset.UTC);
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 20, 8, 0);
    private static final PageQuery PAGE = new PageQuery(0, 20);
    private static final PageResult<Trip> EMPTY = new PageResult<>(List.of(), PAGE, 0);

    @Mock
    private TripRepository tripRepository;

    private TripService tripService;

    @BeforeEach
    void setUp() {
        tripService = serviceWithCutoff(Duration.ZERO);
    }

    private TripService serviceWithCutoff(Duration cutoff) {
        return new TripService(tripRepository, null, null, null, new BookingWindow(CLOCK, VIETNAM, cutoff));
    }

    @Test
    void searchTrips_whenTripsExist_shouldReturnBookableTripsDepartingAfterNow() {
        Long originId = 1L;
        Long destinationId = 2L;
        LocalDate departureDate = LocalDate.of(2026, 10, 25);
        Trip trip = mock(Trip.class);
        PageResult<Trip> expectedTrips = new PageResult<>(List.of(trip), PAGE, 1);

        when(tripRepository.searchBookable(originId, destinationId, departureDate, NOW, PAGE))
                .thenReturn(expectedTrips);

        PageResult<Trip> actualTrips = tripService.searchTrips(
                originId, destinationId, departureDate, PAGE
        );

        assertSame(expectedTrips, actualTrips);
        verify(tripRepository).searchBookable(originId, destinationId, departureDate, NOW, PAGE);
    }

    @Test
    void searchTrips_whenNoTripsExist_shouldReturnEmptyList() {
        Long originId = 1L;
        Long destinationId = 2L;
        LocalDate departureDate = LocalDate.of(2026, 10, 25);

        when(tripRepository.searchBookable(originId, destinationId, departureDate, NOW, PAGE))
                .thenReturn(EMPTY);

        PageResult<Trip> result = tripService.searchTrips(
                originId, destinationId, departureDate, PAGE
        );

        assertTrue(result.items().isEmpty());
    }

    @Test
    void searchTrips_whenAllFiltersAreNull_shouldStillApplyDepartureBound() {
        when(tripRepository.searchBookable(null, null, null, NOW, PAGE)).thenReturn(EMPTY);

        assertTrue(tripService.searchTrips(null, null, null, PAGE).items().isEmpty());

        verify(tripRepository).searchBookable(null, null, null, NOW, PAGE);
        verifyNoMoreInteractions(tripRepository);
    }

    @Test
    void searchTrips_withCutoff_shouldHideTripsClosingForBooking() {
        tripService = serviceWithCutoff(Duration.ofMinutes(30));
        when(tripRepository.searchBookable(1L, 2L, null, NOW.plusMinutes(30), PAGE)).thenReturn(EMPTY);

        assertTrue(tripService.searchTrips(1L, 2L, null, PAGE).items().isEmpty());

        verify(tripRepository).searchBookable(1L, 2L, null, NOW.plusMinutes(30), PAGE);
    }

    @Test
    void getTripById_whenTripExists_shouldReturnTrip() {
        Long tripId = 10L;
        Trip expectedTrip = mock(Trip.class);

        when(tripRepository.findById(tripId))
                .thenReturn(Optional.of(expectedTrip));

        Trip actualTrip = tripService.getTripById(tripId);

        assertSame(expectedTrip, actualTrip);
        verify(tripRepository).findById(tripId);
    }

    @Test
    void getTripById_whenTripDoesNotExist_shouldThrowResourceNotFoundException() {
        Long tripId = 99L;

        when(tripRepository.findById(tripId))
                .thenReturn(Optional.empty());

        ResourceNotFoundException exception = assertThrows(
                ResourceNotFoundException.class,
                () -> tripService.getTripById(tripId)
        );

        assertEquals("Trip not found with id: 99", exception.getMessage());
        verify(tripRepository).findById(tripId);
    }
}
