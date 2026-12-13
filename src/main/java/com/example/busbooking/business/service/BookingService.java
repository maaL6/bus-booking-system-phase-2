package com.example.busbooking.business.service;

import com.example.busbooking.business.admission.AdmissionTripId;
import com.example.busbooking.business.admission.TripAdmission;
import com.example.busbooking.business.paging.PageQuery;
import com.example.busbooking.business.paging.PageResult;
import com.example.busbooking.business.port.repository.BookingIdempotencyRepository;
import com.example.busbooking.business.port.repository.BookingRepository;
import com.example.busbooking.business.port.repository.TripRepository;
import com.example.busbooking.domain.enums.BookingStatus;
import com.example.busbooking.domain.enums.TripStatus;
import com.example.busbooking.domain.exception.*;
import com.example.busbooking.domain.model.Booking;
import com.example.busbooking.domain.model.Trip;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
public class BookingService {
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    private final BookingRepository bookingRepository;
    private final TripRepository tripRepository;
    private final BookingIdempotencyRepository idempotencyRepository;
    private final BookingWindow bookingWindow;

    public BookingService(BookingRepository bookingRepository, TripRepository tripRepository,
                          BookingIdempotencyRepository idempotencyRepository, BookingWindow bookingWindow) {
        this.bookingRepository = bookingRepository;
        this.tripRepository = tripRepository;
        this.idempotencyRepository = idempotencyRepository;
        this.bookingWindow = bookingWindow;
    }

    /**
     * Creates a booking. With an {@code idempotencyKey} (null = no header), the key is registered in this
     * transaction before any seat is touched; repeating the same request with the same key returns the
     * booking created first, whatever its current status.
     */
    @TripAdmission
    @Transactional
    public Booking create(Long userId, @AdmissionTripId Long tripId, String passengerName,
                          String passengerPhone, int quantity, String idempotencyKey) {
        if (idempotencyKey != null && !IDEMPOTENCY_KEY.matcher(idempotencyKey).matches()) {
            throw new InvalidIdempotencyKeyException();
        }
        if (quantity <= 0) throw new BusinessException("Quantity must be greater than zero");
        if (idempotencyKey != null) {
            String requestHash = requestHash(tripId, passengerName, passengerPhone, quantity);
            if (!idempotencyRepository.tryRegister(userId, idempotencyKey, requestHash)) {
                return replay(userId, idempotencyKey, requestHash);
            }
        }
        Booking booking = book(userId, tripId, passengerName, passengerPhone, quantity);
        if (idempotencyKey != null) idempotencyRepository.attachBooking(userId, idempotencyKey, booking.getId());
        return booking;
    }

    /** The key was registered by a transaction that has committed, so its row carries the booking. */
    private Booking replay(Long userId, String idempotencyKey, String requestHash) {
        BookingIdempotencyRepository.Entry entry = idempotencyRepository.find(userId, idempotencyKey)
                .orElseThrow(() -> new IllegalStateException("Idempotency key conflicted but no row was found"));
        if (!entry.requestHash().equals(requestHash)) throw new IdempotencyKeyConflictException();
        if (entry.bookingId() == null) {
            throw new IllegalStateException("Committed idempotency key has no booking");
        }
        return bookingRepository.findById(entry.bookingId())
                .orElseThrow(() -> new IllegalStateException("Idempotency key refers to a missing booking"));
    }

    private static String requestHash(Long tripId, String passengerName, String passengerPhone, int quantity) {
        String request = tripId + "\n" + passengerName + "\n" + passengerPhone + "\n" + quantity;
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(request.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private Booking book(Long userId, Long tripId, String passengerName, String passengerPhone, int quantity) {
        // Trip status is not advanced automatically when a trip departs, so the reservation checks the time too.
        var now = bookingWindow.now();
        BigDecimal unitPrice = tripRepository.reserveSeats(tripId, quantity,
                        bookingWindow.earliestBookableDeparture(now))
                .orElseThrow(() -> reservationFailure(tripId, now));
        BigDecimal total = unitPrice.multiply(BigDecimal.valueOf(quantity));
        Booking booking = new Booking(null, "BK-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20), userId, tripId,
                passengerName, passengerPhone, quantity, unitPrice, total,
                BookingStatus.CONFIRMED, now);
        return bookingRepository.save(booking);
    }

    /** Explains why the conditional reservation changed no row; the trip is read only on this path. */
    private RuntimeException reservationFailure(Long tripId, LocalDateTime now) {
        // Best-effort: this read may see a newer state than the failed UPDATE did; it changes no state.
        Trip trip = tripRepository.findById(tripId).orElse(null);
        if (trip == null) return new ResourceNotFoundException("Trip not found with id: " + tripId);
        if (trip.getStatus() != TripStatus.SCHEDULED) {
            return new BusinessException("Trip is not available for booking");
        }
        if (!bookingWindow.isOpen(trip.getDepartureTime(), now)) {
            return new BusinessException("Trip is no longer open for booking");
        }
        return new InsufficientSeatsException("Not enough available seats");
    }

    @Transactional(readOnly = true)
    public Booking get(Long userId, boolean admin, Long bookingId) {
        Booking booking = bookingRepository.findById(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found with id: " + bookingId));
        verifyAccess(userId, admin, booking);
        return booking;
    }

    @Transactional(readOnly = true)
    public PageResult<Booking> history(Long userId, PageQuery page) {
        return bookingRepository.findByUserId(userId, page);
    }

    @Transactional(readOnly = true)
    public PageResult<Booking> listForAdmin(Long userId, Long tripId, BookingStatus status, PageQuery page) {
        return bookingRepository.findForAdmin(userId, tripId, status, page);
    }

    @Transactional
    public Booking cancel(Long userId, boolean admin, Long bookingId) {
        Booking booking = bookingRepository.findByIdForUpdate(bookingId)
                .orElseThrow(() -> new ResourceNotFoundException("Booking not found with id: " + bookingId));
        verifyAccess(userId, admin, booking);
        if (booking.getStatus() == BookingStatus.CANCELLED) {
            throw new BusinessException("Booking is already cancelled");
        }
        if (!tripRepository.releaseSeats(booking.getTripId(), booking.getQuantity())) {
            throw new BusinessException("Unable to restore available seats");
        }
        return bookingRepository.updateStatus(bookingId, BookingStatus.CANCELLED);
    }

    private void verifyAccess(Long userId, boolean admin, Booking booking) {
        if (!admin && !booking.getUserId().equals(userId)) {
            throw new ForbiddenOperationException("You do not have access to this booking");
        }
    }
}
