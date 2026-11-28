package com.example.busbooking.business;

import com.example.busbooking.business.paging.PageResult;
import com.example.busbooking.business.paging.PageQuery;
import com.example.busbooking.business.port.repository.BookingIdempotencyRepository;
import com.example.busbooking.business.port.repository.BookingRepository;
import com.example.busbooking.business.port.repository.TripRepository;
import com.example.busbooking.business.service.BookingService;
import com.example.busbooking.business.service.BookingWindow;
import com.example.busbooking.domain.enums.BookingStatus;
import com.example.busbooking.domain.enums.TripStatus;
import com.example.busbooking.domain.exception.BusinessException;
import com.example.busbooking.domain.exception.ForbiddenOperationException;
import com.example.busbooking.domain.exception.IdempotencyKeyConflictException;
import com.example.busbooking.domain.exception.InsufficientSeatsException;
import com.example.busbooking.domain.exception.InvalidIdempotencyKeyException;
import com.example.busbooking.domain.exception.ResourceNotFoundException;
import com.example.busbooking.domain.model.Booking;
import com.example.busbooking.domain.model.Trip;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BookingServiceTest {

    private static final Long USER_ID = 1L;
    private static final Long TRIP_ID = 10L;
    private static final Long BOOKING_ID = 100L;
    private static final ZoneId VIETNAM = ZoneId.of("Asia/Ho_Chi_Minh");
    // 2026-10-20 01:00 UTC = 08:00 in Vietnam; trip times are stored as Vietnam local time.
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-20T01:00:00Z"), ZoneOffset.UTC);
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 20, 8, 0);
    private static final LocalDateTime TOMORROW = NOW.plusDays(1);
    private static final String KEY = "order-7f3a_01";
    // SHA-256 hex of "10\nNguyen Van A\n0901234567\n2" (tripId, name, phone, quantity).
    private static final String REQUEST_HASH = "63e1a79ed3d1cb143553291af82866d5071e725aea09452a7907df17b87f2f58";

    @Mock
    private BookingRepository bookingRepository;

    @Mock
    private TripRepository tripRepository;

    @Mock
    private BookingIdempotencyRepository idempotencyRepository;

    private BookingService bookingService;

    @BeforeEach
    void setUp() {
        bookingService = new BookingService(bookingRepository, tripRepository, idempotencyRepository,
                new BookingWindow(CLOCK, VIETNAM, Duration.ZERO));
    }

    @Test
    void create_reservesWithCutoffAndStoresReturnedPrice() {
        when(tripRepository.reserveSeats(TRIP_ID, 2, NOW)).thenReturn(Optional.of(new BigDecimal("150000")));
        Booking savedBooking = mock(Booking.class);
        when(bookingRepository.save(any(Booking.class))).thenReturn(savedBooking);

        Booking result = bookingService.create(USER_ID, TRIP_ID, "Nguyen Van A", "0901234567", 2, null);

        assertSame(savedBooking, result);
        ArgumentCaptor<Booking> captor = ArgumentCaptor.forClass(Booking.class);
        verify(bookingRepository).save(captor.capture());
        Booking newBooking = captor.getValue();
        assertEquals(USER_ID, newBooking.getUserId());
        assertEquals(TRIP_ID, newBooking.getTripId());
        assertEquals(2, newBooking.getQuantity());
        assertEquals(new BigDecimal("150000"), newBooking.getUnitPrice());
        assertEquals(new BigDecimal("300000"), newBooking.getTotalAmount());
        assertEquals(BookingStatus.CONFIRMED, newBooking.getStatus());
        assertNotNull(newBooking.getBookingCode());
        assertTrue(newBooking.getBookingCode().startsWith("BK-"));
        assertEquals(NOW, newBooking.getBookedAt());
        verify(tripRepository, never()).findById(any());
    }

    @Test
    void create_whenQuantityIsZero_shouldRejectWithoutAccessingDatabase() {
        BusinessException exception = assertThrows(BusinessException.class,
                () -> bookingService.create(USER_ID, TRIP_ID, "A", "0901234567", 0, null));

        assertEquals("Quantity must be greater than zero", exception.getMessage());
        verifyNoInteractions(tripRepository, bookingRepository);
    }

    @Test
    void create_missingTripIsNotFound() {
        when(tripRepository.reserveSeats(TRIP_ID, 1, NOW)).thenReturn(Optional.empty());
        when(tripRepository.findById(TRIP_ID)).thenReturn(Optional.empty());

        ResourceNotFoundException exception = assertThrows(ResourceNotFoundException.class,
                () -> bookingService.create(USER_ID, TRIP_ID, "A", "0901234567", 1, null));

        assertEquals("Trip not found with id: " + TRIP_ID, exception.getMessage());
        verifyNoInteractions(bookingRepository);
    }

    @Test
    void create_cancelledTripIsBusinessError() {
        when(tripRepository.reserveSeats(TRIP_ID, 1, NOW)).thenReturn(Optional.empty());
        Trip trip = mock(Trip.class);
        when(tripRepository.findById(TRIP_ID)).thenReturn(Optional.of(trip));
        when(trip.getStatus()).thenReturn(TripStatus.CANCELLED);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> bookingService.create(USER_ID, TRIP_ID, "A", "0901234567", 1, null));

        assertEquals("Trip is not available for booking", exception.getMessage());
        verifyNoInteractions(bookingRepository);
    }

    @Test
    void create_departedTripIsBusinessError() {
        when(tripRepository.reserveSeats(TRIP_ID, 1, NOW)).thenReturn(Optional.empty());
        scheduledTripDepartingAt(NOW.minusHours(1));

        BusinessException exception = assertThrows(BusinessException.class,
                () -> bookingService.create(USER_ID, TRIP_ID, "A", "0901234567", 1, null));

        assertEquals("Trip is no longer open for booking", exception.getMessage());
        verifyNoInteractions(bookingRepository);
    }

    @Test
    void create_whenTripDepartsRightNow_shouldReject() {
        when(tripRepository.reserveSeats(TRIP_ID, 1, NOW)).thenReturn(Optional.empty());
        scheduledTripDepartingAt(NOW);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> bookingService.create(USER_ID, TRIP_ID, "A", "0901234567", 1, null));

        assertEquals("Trip is no longer open for booking", exception.getMessage());
        verifyNoInteractions(bookingRepository);
    }

    @Test
    void create_whenTripDepartsInsideCutoff_shouldReject() {
        bookingService = new BookingService(bookingRepository, tripRepository, idempotencyRepository,
                new BookingWindow(CLOCK, VIETNAM, Duration.ofMinutes(30)));
        when(tripRepository.reserveSeats(TRIP_ID, 1, NOW.plusMinutes(30))).thenReturn(Optional.empty());
        scheduledTripDepartingAt(NOW.plusMinutes(30));

        BusinessException exception = assertThrows(BusinessException.class,
                () -> bookingService.create(USER_ID, TRIP_ID, "A", "0901234567", 1, null));

        assertEquals("Trip is no longer open for booking", exception.getMessage());
        verifyNoInteractions(bookingRepository);
    }

    @Test
    void create_whenCutoffConfigured_shouldReserveOnlyTripsDepartingAfterCutoff() {
        bookingService = new BookingService(bookingRepository, tripRepository, idempotencyRepository,
                new BookingWindow(CLOCK, VIETNAM, Duration.ofMinutes(30)));
        when(tripRepository.reserveSeats(TRIP_ID, 1, NOW.plusMinutes(30)))
                .thenReturn(Optional.of(new BigDecimal("100000")));
        when(bookingRepository.save(any(Booking.class))).thenAnswer(invocation -> invocation.getArgument(0));

        Booking booking = bookingService.create(USER_ID, TRIP_ID, "A", "0901234567", 1, null);

        assertEquals(BookingStatus.CONFIRMED, booking.getStatus());
        assertEquals(NOW, booking.getBookedAt());
    }

    @Test
    void create_fullTripIsInsufficientSeats() {
        when(tripRepository.reserveSeats(TRIP_ID, 2, NOW)).thenReturn(Optional.empty());
        scheduledTripDepartingAt(TOMORROW);

        InsufficientSeatsException exception = assertThrows(InsufficientSeatsException.class,
                () -> bookingService.create(USER_ID, TRIP_ID, "A", "0901234567", 2, null));

        assertEquals("Not enough available seats", exception.getMessage());
        verifyNoInteractions(bookingRepository);
    }

    @Test
    void create_neverLocksTripRow() {
        when(tripRepository.reserveSeats(TRIP_ID, 1, NOW)).thenReturn(Optional.of(new BigDecimal("100000")));
        when(bookingRepository.save(any(Booking.class))).thenAnswer(invocation -> invocation.getArgument(0));
        bookingService.create(USER_ID, TRIP_ID, "A", "0901234567", 1, null);

        when(tripRepository.reserveSeats(TRIP_ID, 2, NOW)).thenReturn(Optional.empty());
        scheduledTripDepartingAt(TOMORROW);
        assertThrows(InsufficientSeatsException.class,
                () -> bookingService.create(USER_ID, TRIP_ID, "A", "0901234567", 2, null));

        verify(tripRepository, never()).findByIdForUpdate(any());
    }

    @Test
    void create_withoutKey_neverTouchesIdempotencyStore() {
        when(tripRepository.reserveSeats(TRIP_ID, 1, NOW)).thenReturn(Optional.of(new BigDecimal("100000")));
        when(bookingRepository.save(any(Booking.class))).thenAnswer(invocation -> invocation.getArgument(0));

        bookingService.create(USER_ID, TRIP_ID, "A", "0901234567", 1, null);

        verifyNoInteractions(idempotencyRepository);
    }

    @Test
    void create_withMalformedKey_rejectsBeforeAnyDatabaseAccess() {
        for (String key : List.of("", " ", "has space", "k".repeat(65), "key!", "ключ")) {
            InvalidIdempotencyKeyException exception = assertThrows(InvalidIdempotencyKeyException.class,
                    () -> bookingService.create(USER_ID, TRIP_ID, "A", "0901234567", 0, key), key);
            assertEquals("Must be 1-64 characters of letters, digits, '-' or '_'", exception.getMessage());
        }
        verifyNoInteractions(idempotencyRepository, tripRepository, bookingRepository);
    }

    @Test
    void create_withKeyAndZeroQuantity_rejectsBeforeRegisteringKey() {
        assertThrows(BusinessException.class,
                () -> bookingService.create(USER_ID, TRIP_ID, "A", "0901234567", 0, KEY));

        verifyNoInteractions(idempotencyRepository, tripRepository, bookingRepository);
    }

    @Test
    void create_withNewKey_registersHashThenReservesSavesAndAttachesBooking() {
        when(idempotencyRepository.tryRegister(USER_ID, KEY, REQUEST_HASH)).thenReturn(true);
        when(tripRepository.reserveSeats(TRIP_ID, 2, NOW)).thenReturn(Optional.of(new BigDecimal("150000")));
        Booking saved = mock(Booking.class);
        when(saved.getId()).thenReturn(BOOKING_ID);
        when(bookingRepository.save(any(Booking.class))).thenReturn(saved);

        assertSame(saved, bookingService.create(USER_ID, TRIP_ID, "Nguyen Van A", "0901234567", 2, KEY));

        InOrder order = inOrder(idempotencyRepository, tripRepository, bookingRepository);
        order.verify(idempotencyRepository).tryRegister(USER_ID, KEY, REQUEST_HASH);
        order.verify(tripRepository).reserveSeats(TRIP_ID, 2, NOW);
        order.verify(bookingRepository).save(any(Booking.class));
        order.verify(idempotencyRepository).attachBooking(USER_ID, KEY, BOOKING_ID);
        verify(idempotencyRepository, never()).find(any(), any());
    }

    @Test
    void create_withNewKey_whenSeatsRunOut_doesNotAttachBooking() {
        when(idempotencyRepository.tryRegister(USER_ID, KEY, REQUEST_HASH)).thenReturn(true);
        when(tripRepository.reserveSeats(TRIP_ID, 2, NOW)).thenReturn(Optional.empty());
        scheduledTripDepartingAt(TOMORROW);

        assertThrows(InsufficientSeatsException.class,
                () -> bookingService.create(USER_ID, TRIP_ID, "Nguyen Van A", "0901234567", 2, KEY));

        verify(idempotencyRepository, never()).attachBooking(any(), any(), any());
        verifyNoInteractions(bookingRepository);
    }

    @Test
    void create_replayWithSameRequest_returnsStoredBookingWithoutTouchingSeats() {
        when(idempotencyRepository.tryRegister(USER_ID, KEY, REQUEST_HASH)).thenReturn(false);
        when(idempotencyRepository.find(USER_ID, KEY))
                .thenReturn(Optional.of(new BookingIdempotencyRepository.Entry(REQUEST_HASH, BOOKING_ID)));
        Booking existing = mock(Booking.class);
        when(bookingRepository.findById(BOOKING_ID)).thenReturn(Optional.of(existing));

        assertSame(existing, bookingService.create(USER_ID, TRIP_ID, "Nguyen Van A", "0901234567", 2, KEY));

        verifyNoInteractions(tripRepository);
        verify(bookingRepository, never()).save(any());
        verify(idempotencyRepository, never()).attachBooking(any(), any(), any());
    }

    @Test
    void create_replayWithDifferentRequest_isKeyConflict() {
        when(idempotencyRepository.tryRegister(eq(USER_ID), eq(KEY), anyString())).thenReturn(false);
        when(idempotencyRepository.find(USER_ID, KEY))
                .thenReturn(Optional.of(new BookingIdempotencyRepository.Entry(REQUEST_HASH, BOOKING_ID)));

        IdempotencyKeyConflictException exception = assertThrows(IdempotencyKeyConflictException.class,
                () -> bookingService.create(USER_ID, TRIP_ID, "Nguyen Van A", "0901234567", 1, KEY));

        assertEquals("Idempotency-Key was already used with a different request", exception.getMessage());
        verifyNoInteractions(tripRepository, bookingRepository);
    }

    @Test
    void create_conflictingKeyWithoutBooking_isIllegalState() {
        when(idempotencyRepository.tryRegister(USER_ID, KEY, REQUEST_HASH)).thenReturn(false);
        when(idempotencyRepository.find(USER_ID, KEY))
                .thenReturn(Optional.of(new BookingIdempotencyRepository.Entry(REQUEST_HASH, null)));

        assertThrows(IllegalStateException.class,
                () -> bookingService.create(USER_ID, TRIP_ID, "Nguyen Van A", "0901234567", 2, KEY));

        verifyNoInteractions(tripRepository, bookingRepository);
    }

    private Trip scheduledTripDepartingAt(LocalDateTime departure) {
        Trip trip = mock(Trip.class);
        when(tripRepository.findById(TRIP_ID)).thenReturn(Optional.of(trip));
        when(trip.getStatus()).thenReturn(TripStatus.SCHEDULED);
        when(trip.getDepartureTime()).thenReturn(departure);
        return trip;
    }

    @Test
    void get_whenOwnerRequestsBooking_shouldReturnBooking() {
        Booking booking = mock(Booking.class);
        when(bookingRepository.findById(BOOKING_ID)).thenReturn(Optional.of(booking));
        when(booking.getUserId()).thenReturn(USER_ID);

        assertSame(booking, bookingService.get(USER_ID, false, BOOKING_ID));
    }

    @Test
    void get_whenAnotherUserRequestsBooking_shouldThrowForbidden() {
        Booking booking = mock(Booking.class);
        when(bookingRepository.findById(BOOKING_ID)).thenReturn(Optional.of(booking));
        when(booking.getUserId()).thenReturn(2L);

        assertThrows(ForbiddenOperationException.class,
                () -> bookingService.get(USER_ID, false, BOOKING_ID));
    }

    @Test
    void get_whenAdminRequestsBooking_shouldReturnBooking() {
        Booking booking = mock(Booking.class);
        when(bookingRepository.findById(BOOKING_ID)).thenReturn(Optional.of(booking));

        assertSame(booking, bookingService.get(USER_ID, true, BOOKING_ID));
    }

    @Test
    void history_shouldReturnUserBookings() {
        PageQuery page = new PageQuery(0, 20);
        PageResult<Booking> bookings = new PageResult<>(List.of(mock(Booking.class), mock(Booking.class)), page, 2);
        when(bookingRepository.findByUserId(USER_ID, page)).thenReturn(bookings);

        assertSame(bookings, bookingService.history(USER_ID, page));
        verify(bookingRepository).findByUserId(USER_ID, page);
    }

    @Test
    void cancel_releasesSeatsAndMarksCancelled() {
        confirmedBooking();
        when(tripRepository.releaseSeats(TRIP_ID, 2)).thenReturn(true);
        Booking cancelledBooking = mock(Booking.class);
        when(bookingRepository.updateStatus(BOOKING_ID, BookingStatus.CANCELLED))
                .thenReturn(cancelledBooking);

        Booking result = bookingService.cancel(USER_ID, false, BOOKING_ID);

        assertSame(cancelledBooking, result);
        InOrder order = inOrder(bookingRepository, tripRepository);
        order.verify(bookingRepository).findByIdForUpdate(BOOKING_ID);
        order.verify(tripRepository).releaseSeats(TRIP_ID, 2);
        order.verify(bookingRepository).updateStatus(BOOKING_ID, BookingStatus.CANCELLED);
        verifyNoMoreInteractions(tripRepository);
    }

    @Test
    void cancel_overCapacityIsBusinessError() {
        confirmedBooking();
        when(tripRepository.releaseSeats(TRIP_ID, 2)).thenReturn(false);

        BusinessException exception = assertThrows(BusinessException.class,
                () -> bookingService.cancel(USER_ID, false, BOOKING_ID));

        assertEquals("Unable to restore available seats", exception.getMessage());
        verify(bookingRepository, never()).updateStatus(anyLong(), any(BookingStatus.class));
    }

    private void confirmedBooking() {
        Booking booking = mock(Booking.class);
        when(bookingRepository.findByIdForUpdate(BOOKING_ID)).thenReturn(Optional.of(booking));
        when(booking.getUserId()).thenReturn(USER_ID);
        when(booking.getStatus()).thenReturn(BookingStatus.CONFIRMED);
        when(booking.getTripId()).thenReturn(TRIP_ID);
        when(booking.getQuantity()).thenReturn(2);
    }

    @Test
    void cancel_whenNotOwner_shouldThrowForbiddenAndNotRestoreSeats() {
        Booking booking = mock(Booking.class);
        when(bookingRepository.findByIdForUpdate(BOOKING_ID)).thenReturn(Optional.of(booking));
        when(booking.getUserId()).thenReturn(2L);

        assertThrows(ForbiddenOperationException.class,
                () -> bookingService.cancel(USER_ID, false, BOOKING_ID));
        verifyNoInteractions(tripRepository);
        verify(bookingRepository, never()).updateStatus(anyLong(), any(BookingStatus.class));
    }

    @Test
    void cancel_whenAlreadyCancelled_shouldReject() {
        Booking booking = mock(Booking.class);
        when(bookingRepository.findByIdForUpdate(BOOKING_ID)).thenReturn(Optional.of(booking));
        when(booking.getUserId()).thenReturn(USER_ID);
        when(booking.getStatus()).thenReturn(BookingStatus.CANCELLED);

        assertThrows(BusinessException.class,
                () -> bookingService.cancel(USER_ID, false, BOOKING_ID));
        verifyNoInteractions(tripRepository);
        verify(bookingRepository, never()).updateStatus(anyLong(), any(BookingStatus.class));
    }
}
