package com.example.busbooking.data.repository;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.TypedQuery;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.support.PageableExecutionUtils;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Builds the bookable-trip search from only the filters that are present, so PostgreSQL sees
 * plain predicates (no {@code ? = true OR ...} skip flags) and can use the partial trip indexes.
 */
class TripSearchRepositoryImpl implements TripSearchRepository {

    private static final String SELECT_ROWS = """
            SELECT new com.example.busbooking.data.repository.TripSearchRow(
                t.id, t.routeId, t.vehicleId, t.departureTime, t.arrivalTime, t.price,
                t.availableSeats, t.status,
                o.name, d.name, r.estimatedDurationMinutes,
                v.vehicleType, v.seatCapacity, op.name)
            FROM TripEntity t
            JOIN t.route r
            JOIN r.origin o
            JOIN r.destination d
            JOIN t.vehicle v
            JOIN v.operator op
            """;
    private static final String COUNT = "SELECT count(t) FROM TripEntity t";
    private static final String JOIN_ROUTE = " JOIN t.route r";
    // Literal enum constant: the SQL carries status = 'SCHEDULED', matching the partial indexes.
    private static final String BOOKABLE =
            " WHERE t.status = com.example.busbooking.domain.enums.TripStatus.SCHEDULED"
            + " AND t.departureTime > :departsAfter";
    private static final String ORDER = " ORDER BY t.departureTime ASC, t.id ASC";

    @PersistenceContext
    private EntityManager entityManager;

    @Override
    public Page<TripSearchRow> searchBookable(Long originId, Long destinationId,
            LocalDateTime dateStart, LocalDateTime dateEnd,
            LocalDateTime departsAfter, Pageable pageable) {
        if ((dateStart == null) != (dateEnd == null)) {
            throw new IllegalArgumentException("Departure date range must have both bounds");
        }
        String filters = filters(originId, destinationId, dateStart);

        TypedQuery<TripSearchRow> rows = entityManager.createQuery(
                SELECT_ROWS + BOOKABLE + filters + ORDER, TripSearchRow.class);
        bind(rows, originId, destinationId, dateStart, dateEnd, departsAfter);
        if (pageable.isPaged()) {
            rows.setFirstResult((int) pageable.getOffset());
            rows.setMaxResults(pageable.getPageSize());
        }
        List<TripSearchRow> content = rows.getResultList();

        return PageableExecutionUtils.getPage(content, pageable, () -> {
            boolean routeFilter = originId != null || destinationId != null;
            TypedQuery<Long> count = entityManager.createQuery(
                    COUNT + (routeFilter ? JOIN_ROUTE : "") + BOOKABLE + filters, Long.class);
            bind(count, originId, destinationId, dateStart, dateEnd, departsAfter);
            return count.getSingleResult();
        });
    }

    private static String filters(Long originId, Long destinationId, LocalDateTime dateStart) {
        StringBuilder where = new StringBuilder();
        if (originId != null) {
            where.append(" AND r.originId = :originId");
        }
        if (destinationId != null) {
            where.append(" AND r.destinationId = :destinationId");
        }
        if (dateStart != null) {
            where.append(" AND t.departureTime >= :dateStart AND t.departureTime < :dateEnd");
        }
        return where.toString();
    }

    private static void bind(TypedQuery<?> query, Long originId, Long destinationId,
            LocalDateTime dateStart, LocalDateTime dateEnd, LocalDateTime departsAfter) {
        query.setParameter("departsAfter", departsAfter);
        if (originId != null) {
            query.setParameter("originId", originId);
        }
        if (destinationId != null) {
            query.setParameter("destinationId", destinationId);
        }
        if (dateStart != null) {
            query.setParameter("dateStart", dateStart);
            query.setParameter("dateEnd", dateEnd);
        }
    }
}
