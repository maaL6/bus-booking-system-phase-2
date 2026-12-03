package com.example.busbooking.data;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Page;
import com.example.busbooking.business.paging.PageResult;
import com.example.busbooking.business.paging.PageQuery;
import com.example.busbooking.cache.AppCacheClient;
import com.example.busbooking.data.adapter.TripRepositoryAdapter;
import com.example.busbooking.data.entity.TripEntity;
import com.example.busbooking.data.mapper.TripPersistenceMapper;
import com.example.busbooking.data.repository.SpringDataTripRepository;
import com.example.busbooking.data.repository.TripSearchRow;
import com.example.busbooking.domain.model.Trip;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class TripRepositoryAdapterTest {

    @Mock
    private SpringDataTripRepository repository;

    @Mock
    private TripPersistenceMapper mapper;

    @Mock
    private Trip trip;

    @Mock
    private AppCacheClient cache;

    @Mock
    private EntityManager entityManager;

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 10, 20, 8, 0);

    @Test
    void search_withoutDatePassesBothDateBoundsAsNull() {
        when(repository.searchBookable(null, 2L, null, null, NOW, PageRequest.of(0, 20))).thenReturn(Page.empty());
        TripRepositoryAdapter adapter = new TripRepositoryAdapter(repository, mapper);

        assertEquals(List.of(), adapter.searchBookable(null, 2L, null, NOW, PageQuery.of(null, null)).items());

        verify(repository).searchBookable(null, 2L, null, null, NOW, PageRequest.of(0, 20));
        verifyNoInteractions(mapper);
    }

    @Test
    void search_withDateUsesHalfOpenWholeDayRange() {
        TripSearchRow row = new TripSearchRow(7L, 1L, 3L, LocalDateTime.of(2026, 10, 25, 8, 0),
                LocalDateTime.of(2026, 10, 25, 10, 0), new java.math.BigDecimal("150000.00"), 4,
                com.example.busbooking.domain.enums.TripStatus.SCHEDULED,
                "Origin", "Destination", 120, "SLEEPER", 10, "Operator");
        when(repository.searchBookable(eq(1L), eq(2L),
                eq(LocalDate.of(2026, 10, 25).atStartOfDay()),
                eq(LocalDate.of(2026, 10, 26).atStartOfDay()), eq(NOW), eq(PageRequest.of(2, 5))))
                .thenReturn(new PageImpl<>(List.of(row), PageRequest.of(2, 5), 11));
        when(mapper.toDomain(row)).thenReturn(trip);
        TripRepositoryAdapter adapter = new TripRepositoryAdapter(repository, mapper);

        PageResult<Trip> result = adapter.searchBookable(1L, 2L, LocalDate.of(2026, 10, 25), NOW, new PageQuery(2, 5));

        assertEquals(List.of(trip), result.items());
        assertEquals(2, result.page());
        assertEquals(5, result.size());
        assertEquals(11, result.totalElements());

        verify(mapper).toDomain(row);
    }

    @Test
    void reserveSeats_invalidatesOnlyTheTripSeatsAfterASuccessfulReservation() {
        TripRepositoryAdapter adapter = adapterWithNativeQuery(query -> when(query.getResultList())
                .thenReturn(List.of(new BigDecimal("150000.00"))));

        assertEquals(Optional.of(new BigDecimal("150000.00")), adapter.reserveSeats(7L, 2, NOW));

        verify(cache).afterCommitInvalidateTripSeats(7L);
        verifyNoMoreInteractions(cache);
    }

    @Test
    void reserveSeats_doesNotInvalidateWhenNothingWasReserved() {
        TripRepositoryAdapter adapter = adapterWithNativeQuery(query -> when(query.getResultList())
                .thenReturn(List.of()));

        assertEquals(Optional.empty(), adapter.reserveSeats(7L, 2, NOW));

        verifyNoInteractions(cache);
    }

    @Test
    void releaseSeats_invalidatesOnlyTheTripSeatsAfterASuccessfulRelease() {
        TripRepositoryAdapter adapter = adapterWithNativeQuery(query -> when(query.executeUpdate()).thenReturn(1));

        assertTrue(adapter.releaseSeats(7L, 2));

        verify(cache).afterCommitInvalidateTripSeats(7L);
        verifyNoMoreInteractions(cache);
    }

    @Test
    void releaseSeats_doesNotInvalidateWhenNothingWasReleased() {
        TripRepositoryAdapter adapter = adapterWithNativeQuery(query -> when(query.executeUpdate()).thenReturn(0));

        assertFalse(adapter.releaseSeats(7L, 2));

        verifyNoInteractions(cache);
    }

    @Test
    void save_invalidatesTheWholeTripIncludingCachedSearchPages() {
        TripEntity entity = new TripEntity();
        Trip saved = mock(Trip.class);
        when(repository.findById(7L)).thenReturn(Optional.of(entity));
        when(repository.saveAndFlush(entity)).thenReturn(entity);
        when(mapper.toDomain(entity)).thenReturn(saved);
        when(trip.getId()).thenReturn(7L);
        when(saved.getId()).thenReturn(7L);
        TripRepositoryAdapter adapter = new TripRepositoryAdapter(repository, mapper, cache);
        ReflectionTestUtils.setField(adapter, "entityManager", entityManager);

        assertEquals(saved, adapter.save(trip));

        verify(entityManager).refresh(entity);
        // A save can change status, route or departure, which search pages filter on: the seats-only
        // invalidation would leave cancelled or moved trips in cached search results.
        verify(cache).afterCommitInvalidateTrip(7L);
        verifyNoMoreInteractions(cache);
    }

    private TripRepositoryAdapter adapterWithNativeQuery(Consumer<Query> stubResult) {
        Query query = mock(Query.class, RETURNS_SELF);
        when(entityManager.createNativeQuery(anyString())).thenReturn(query);
        stubResult.accept(query);
        TripRepositoryAdapter adapter = new TripRepositoryAdapter(repository, mapper, cache);
        ReflectionTestUtils.setField(adapter, "entityManager", entityManager);
        return adapter;
    }

    @Test
    void search_requiresDepartureBound() {
        TripRepositoryAdapter adapter = new TripRepositoryAdapter(repository, mapper);

        org.junit.jupiter.api.Assertions.assertThrows(NullPointerException.class,
                () -> adapter.searchBookable(1L, 2L, null, null, PageQuery.of(null, null)));
        verifyNoInteractions(repository);
    }
}
