package com.example.busbooking.business;

import com.example.busbooking.business.paging.PageResult;
import com.example.busbooking.business.paging.PageQuery;
import com.example.busbooking.business.port.repository.*;
import com.example.busbooking.business.service.BookingService;
import com.example.busbooking.domain.enums.BookingStatus;
import com.example.busbooking.domain.model.Booking;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AdminBookingServiceTest {
    BookingRepository repository = mock(BookingRepository.class);
    BookingService service = new BookingService(repository, mock(TripRepository.class), mock(BookingIdempotencyRepository.class),
            new com.example.busbooking.business.service.BookingWindow(java.time.Clock.systemUTC(),
                    java.time.ZoneId.of("Asia/Ho_Chi_Minh"), java.time.Duration.ZERO));

    @Test void filtersAreDelegatedAndResultsAreNotRestrictedToCurrentUser() {
        Booking booking = mock(Booking.class);
        PageQuery page = new PageQuery(1, 5);
        when(repository.findForAdmin(7L, 9L, BookingStatus.CONFIRMED, page))
                .thenReturn(new PageResult<>(List.of(booking), page, 6));
        PageResult<Booking> result = service.listForAdmin(7L, 9L, BookingStatus.CONFIRMED, page);
        assertThat(result.items()).containsExactly(booking);
        assertThat(result.totalElements()).isEqualTo(6);
        verify(repository).findForAdmin(7L, 9L, BookingStatus.CONFIRMED, page);
    }

    @Test void noFiltersRequestsBookingsAcrossAllUsers() {
        PageQuery page = PageQuery.of(null, null);
        when(repository.findForAdmin(null, null, null, page)).thenReturn(new PageResult<>(List.of(), page, 0));
        assertThat(service.listForAdmin(null, null, null, page).items()).isEmpty();
        verify(repository).findForAdmin(null, null, null, page);
    }
}
