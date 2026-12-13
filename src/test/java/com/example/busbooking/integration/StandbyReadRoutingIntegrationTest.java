package com.example.busbooking.integration;

import com.example.busbooking.business.paging.PageQuery;
import com.example.busbooking.business.port.repository.UserRepository;
import com.example.busbooking.business.service.BookingService;
import com.example.busbooking.business.service.LocationService;
import com.example.busbooking.business.service.TripService;
import com.example.busbooking.domain.exception.ResourceNotFoundException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.net.ConnectException;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Wires the real services to a read DataSource that cannot be reached: a use case that reaches the
 * standby fails to connect, one that reads the primary works. This pins which use cases may read
 * replication-lagged data and checks that the marker survives the real proxy and transaction setup.
 */
@SpringBootTest(properties = {
        "app.datasource.read.url=jdbc:postgresql://127.0.0.1:1/unreachable_standby?connectTimeout=1",
        "spring.datasource.hikari.connection-timeout=250",
        "spring.datasource.hikari.minimum-idle=0"
})
@ActiveProfiles("test")
class StandbyReadRoutingIntegrationTest {

    private static final PageQuery FIRST_PAGE = PageQuery.of(0, 20);

    @Autowired TripService trips;
    @Autowired LocationService locations;
    @Autowired BookingService bookings;
    @Autowired UserRepository users;

    @Test
    void publicCatalogReadsGoToTheStandby() {
        assertReachedStandby(() -> trips.searchTrips(1L, 2L, LocalDate.of(2030, 1, 1), FIRST_PAGE));
        assertReachedStandby(() -> trips.getTripById(1L));
        assertReachedStandby(() -> locations.searchCatalog(""));
    }

    @Test
    void readsThatMustSeeTheirOwnWritesStayOnThePrimary() {
        assertThatThrownBy(() -> bookings.get(1L, true, Long.MAX_VALUE))
                .isInstanceOf(ResourceNotFoundException.class);
        assertThatCode(() -> bookings.history(Long.MAX_VALUE, FIRST_PAGE)).doesNotThrowAnyException();
        assertThatCode(() -> bookings.listForAdmin(null, null, null, FIRST_PAGE)).doesNotThrowAnyException();
        assertThatCode(() -> trips.listForAdmin(null, null, null, FIRST_PAGE)).doesNotThrowAnyException();
        assertThatCode(() -> locations.search("")).doesNotThrowAnyException();
        assertThat(users.findByEmail("nobody@standby-routing.test")).isEmpty();
    }

    private static void assertReachedStandby(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).hasRootCauseInstanceOf(ConnectException.class);
    }
}
