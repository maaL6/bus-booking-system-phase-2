package com.example.busbooking.data.adapter;

import com.example.busbooking.business.paging.PageQuery;
import com.example.busbooking.business.paging.PageResult;
import com.example.busbooking.data.entity.BookingEntity;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;

import com.example.busbooking.business.port.repository.BookingRepository;
import com.example.busbooking.data.entity.BookingEntity;
import com.example.busbooking.data.mapper.BookingPersistenceMapper;
import com.example.busbooking.data.repository.SpringDataBookingRepository;
import com.example.busbooking.domain.enums.BookingStatus;
import com.example.busbooking.domain.model.Booking;
import org.springframework.stereotype.Component;
import java.util.List;
import java.util.Optional;

@Component
public class BookingRepositoryAdapter implements BookingRepository {
    private final SpringDataBookingRepository repository;
    private final BookingPersistenceMapper mapper;

    public BookingRepositoryAdapter(SpringDataBookingRepository repository, BookingPersistenceMapper mapper) {
        this.repository = repository;
        this.mapper = mapper;
    }

    public Booking save(Booking booking) {
        return mapper.toDomain(repository.save(mapper.toEntity(booking)));
    }
    public long countConfirmedSeats(Long tripId) {
        return repository.countSeats(tripId, BookingStatus.CONFIRMED);
    }
    public PageResult<Booking> findForAdmin(Long userId, Long tripId, BookingStatus status, PageQuery page) {
        return toResult(repository.findForAdmin(userId, tripId, status, userId == null, tripId == null, status == null,
                PageRequest.of(page.page(), page.size())), page);
    }
    public Optional<Booking> findById(Long id) {
        return repository.findById(id).map(mapper::toDomain);
    }
    public Optional<Booking> findByIdForUpdate(Long id) {
        return repository.findByIdForUpdate(id).map(mapper::toDomain);
    }
    public PageResult<Booking> findByUserId(Long userId, PageQuery page) {
        return toResult(repository.findAllByUserIdOrderByBookedAtDescIdDesc(userId,
                PageRequest.of(page.page(), page.size())), page);
    }

    private PageResult<Booking> toResult(Page<BookingEntity> entities, PageQuery page) {
        return new PageResult<>(entities.getContent().stream().map(mapper::toDomain).toList(),
                page, entities.getTotalElements());
    }
    public Booking updateStatus(Long id, BookingStatus status) {
        if (repository.updateStatus(id, status) != 1) {
            throw new IllegalStateException("Expected one status update for the locked booking");
        }
        return repository.findById(id).map(mapper::toDomain).orElseThrow();
    }
}
