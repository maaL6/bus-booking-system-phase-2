package com.example.busbooking.data.adapter;

import com.example.busbooking.business.port.repository.TripRepository;
import com.example.busbooking.data.entity.TripEntity;
import com.example.busbooking.data.mapper.TripPersistenceMapper;
import com.example.busbooking.data.repository.SpringDataTripRepository;
import com.example.busbooking.data.repository.TripSearchRow;
import com.example.busbooking.domain.model.Trip;
import com.example.busbooking.business.paging.PageQuery;
import com.example.busbooking.business.paging.PageResult;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;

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

    public TripRepositoryAdapter(
            SpringDataTripRepository springDataTripRepository,
            TripPersistenceMapper tripPersistenceMapper) {
        this.springDataTripRepository = springDataTripRepository;
        this.tripPersistenceMapper = tripPersistenceMapper;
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
        return tripPersistenceMapper.toDomain(entity);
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

    @Override
    public boolean updateAvailableSeats(Long tripId, int seatDelta) {
        return springDataTripRepository.updateAvailableSeats(tripId, seatDelta) == 1;
    }
}
