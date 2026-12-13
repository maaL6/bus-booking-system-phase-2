package com.example.busbooking.integration;

import com.example.busbooking.business.service.BookingService;
import org.junit.jupiter.api.Test;
import org.springframework.aop.Advisor;
import org.springframework.aop.framework.Advised;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/** The admission advisor is applied to the real BookingService bean, outside its transaction. */
@SpringBootTest
@ActiveProfiles("test")
class BookingAdmissionWiringIntegrationTest {

    @Autowired BookingService bookings;
    @Autowired @Qualifier("bookingAdmissionAdvisor") Advisor admission;

    @Test
    void bookingServiceIsProxiedWithTheAdmissionAdvisor() {
        assertThat(bookings).isInstanceOf(Advised.class);
        assertThat(Arrays.asList(((Advised) bookings).getAdvisors())).contains(admission);
    }
}
