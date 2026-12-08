package com.example.busbooking.data.adapter;

import com.example.busbooking.business.port.repository.TripRepository;
import com.example.busbooking.cache.AppCacheClient;
import com.example.busbooking.data.entity.TripEntity;
import com.example.busbooking.data.mapper.TripPersistenceMapper;
import com.example.busbooking.data.repository.SpringDataTripRepository;
import com.example.busbooking.data.repository.TripSearchRow;
import com.example.busbooking.domain.model.Trip;
import com.example.busbooking.business.paging.PageQuery;
import com.example.busbooking.business.paging.PageResult;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Component
public class TripRepositoryAdapter implements TripRepository {

    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager entityManager;

    private final SpringDataTripRepository springDataTripRepository;
    private final TripPersistenceMapper tripPersistenceMapper;
    private final AppCacheClient cache;

    public TripRepositoryAdapter(
            SpringDataTripRepository springDataTripRepository,
            TripPersistenceMapper tripPersistenceMapper) {
        this(springDataTripRepository, tripPersistenceMapper, AppCacheClient.noop());
    }

    @Autowired
    public TripRepositoryAdapter(
            SpringDataTripRepository springDataTripRepository,
            TripPersistenceMapper tripPersistenceMapper,
            AppCacheClient cache) {
        this.springDataTripRepository = springDataTripRepository;
        this.tripPersistenceMapper = tripPersistenceMapper;
        this.cache = cache;
    }

    @Override
    public PageResult<Trip> findForAdmin(Long routeId, com.example.busbooking.domain.enums.TripStatus status,
                                         LocalDate departureDate, PageQuery page) {
        return toResult(springDataTripRepository.findForAdmin(routeId, status,
                departureDate == null ? null : departureDate.atStartOfDay(),
                departureDate == null ? null : departureDate.plusDays(1).atStartOfDay(),
                routeId == null, status == null, departureDate == null, PageRequest.of(page.page(), page.size())), page);
    }

    @Override
    public Trip save(Trip trip) {
        TripEntity entity = trip.getId() == null ? new TripEntity()
                : springDataTripRepository.findById(trip.getId()).orElseThrow();
        entity.updateDetails(trip.getRouteId(), trip.getVehicleId(), trip.getDepartureTime(),
                trip.getArrivalTime(), trip.getPrice(), trip.getAvailableSeats(), trip.getStatus());
        entity = springDataTripRepository.saveAndFlush(entity);
        // Scalar foreign keys own these columns. Refresh only this trip after flushing so read-only
        // route/vehicle associations reflect changed IDs, without clearing other pending work.
        entityManager.refresh(entity);
        Trip saved = tripPersistenceMapper.toDomain(entity);
        cache.afterCommitInvalidateTrip(saved.getId());
        return saved;
    }

    @Override
    public PageResult<Trip> searchBookable(
            Long originId,
            Long destinationId,
            LocalDate departureDate,
            LocalDateTime departsAfter,
            PageQuery page) {
        Objects.requireNonNull(departsAfter, "departsAfter");
        Objects.requireNonNull(page, "page");

        Page<TripSearchRow> rows = springDataTripRepository.searchBookable(
                originId,
                destinationId,
                departureDate == null ? null : departureDate.atStartOfDay(),
                departureDate == null ? null : departureDate.plusDays(1).atStartOfDay(),
                departsAfter,
                PageRequest.of(page.page(), page.size())
        );
        return new PageResult<>(rows.getContent().stream().map(tripPersistenceMapper::toDomain).toList(),
                page, rows.getTotalElements());
    }

    private PageResult<Trip> toResult(Page<TripEntity> entities, PageQuery page) {
        return new PageResult<>(entities.getContent().stream().map(tripPersistenceMapper::toDomain).toList(),
                page, entities.getTotalElements());
    }

    @Override
    public Optional<Trip> findById(Long tripId) {
        return springDataTripRepository.findDetailedById(tripId)
                .map(tripPersistenceMapper::toDomain);
    }

    @Override
    public Optional<Trip> findByIdForUpdate(Long tripId) {
        return springDataTripRepository.findByIdForUpdate(tripId)
                .map(tripPersistenceMapper::toDomain);
    }

    /*
     * The two native UPDATEs below change trips rows without going through the persistence context.
     * Callers must not hold a managed TripEntity for the same trip in the transaction: the booking flow
     * only loads the trip (findById) after a failed reservation, to classify the error, and never
     * flushes it back.
     *
     * A concurrent admin update/cancel holds the row lock (findByIdForUpdate); these statements wait
     * for it and then re-evaluate their WHERE clause against the committed row (READ COMMITTED).
     */

    @Override
    public Optional<BigDecimal> reserveSeats(Long tripId, int quantity, LocalDateTime departsAfter) {
        Objects.requireNonNull(departsAfter, "departsAfter");
        List<?> prices = entityManager.createNativeQuery("""
                UPDATE trips
                   SET available_seats = available_seats - :qty
                 WHERE id = :tripId AND status = 'SCHEDULED'
                   AND available_seats >= :qty AND departure_time > :departsAfter
                RETURNING price
                """)
                .setParameter("qty", quantity)
                .setParameter("tripId", tripId)
                .setParameter("departsAfter", departsAfter)
                .getResultList();
        Optional<BigDecimal> price = prices.stream().findFirst().map(BigDecimal.class::cast);
        if (price.isPresent()) {
            cache.afterCommitInvalidateTripSeats(tripId);
        }
        return price;
    }

    // Correlated subquery, not UPDATE ... FROM vehicles: if an admin changes the trip's vehicle while this
    // statement waits for the row lock, PostgreSQL's recheck re-reads the trip but would reuse the old joined
    // vehicle row; the subquery is evaluated against the rechecked trip row instead.
    @Override
    public boolean releaseSeats(Long tripId, int quantity) {
        boolean released = entityManager.createNativeQuery("""
                UPDATE trips t
                   SET available_seats = t.available_seats + :qty
                 WHERE t.id = :tripId
                   AND t.available_seats + :qty <= (SELECT v.seat_capacity FROM vehicles v WHERE v.id = t.vehicle_id)
                """)
                .setParameter("qty", quantity)
                .setParameter("tripId", tripId)
                .executeUpdate() == 1;
        if (released) {
            cache.afterCommitInvalidateTripSeats(tripId);
        }
        return released;
    }
}
