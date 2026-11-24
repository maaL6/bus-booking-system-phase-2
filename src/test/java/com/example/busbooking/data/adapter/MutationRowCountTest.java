package com.example.busbooking.data.adapter;

import com.example.busbooking.business.port.repository.UserRepository;
import com.example.busbooking.data.mapper.BookingPersistenceMapper;
import com.example.busbooking.data.repository.SpringDataBookingRepository;
import com.example.busbooking.domain.enums.BookingStatus;
import com.example.busbooking.domain.enums.RoleName;
import com.example.busbooking.domain.model.User;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MutationRowCountTest {
    @Test
    void bookingStatusRequiresExactlyOneAffectedRow() {
        var repository = mock(SpringDataBookingRepository.class);
        var mapper = mock(BookingPersistenceMapper.class);
        var adapter = new BookingRepositoryAdapter(repository, mapper);
        when(repository.updateStatus(1L, BookingStatus.CANCELLED)).thenReturn(0, 2);
        for (int attempt = 0; attempt < 2; attempt++) {
            assertThatThrownBy(() -> adapter.updateStatus(1L, BookingStatus.CANCELLED))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("one status update");
        }
        verifyNoInteractions(mapper);
    }

    @Test
    void roleUpdateCannotReturnAnUnchangedAccountAsSuccess() throws Exception {
        var jdbc = mock(JdbcTemplate.class);
        var users = mock(UserRepository.class);
        var adapter = new RoleManagementRepositoryAdapter(jdbc, users);
        mockAccount(jdbc, 1L, "SUPER_ADMIN");
        mockAccount(jdbc, 2L, "USER");
        when(jdbc.queryForList(anyString(), eq(Long.class), eq("ADMIN"))).thenReturn(List.of(3L));

        assertThatThrownBy(() -> adapter.changeRole(1L, 2L, RoleName.ADMIN))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("one role update");
        verifyNoInteractions(users);
    }

    @Test
    void pendingAccountCannotSucceedWhenChallengeWasNotInserted() {
        var jdbc = mock(JdbcTemplate.class);
        var users = mock(UserRepository.class);
        var adapter = new EmailVerificationRepositoryAdapter(jdbc, users);
        var pending = mock(User.class);
        when(pending.getId()).thenReturn(null);
        var saved = mock(User.class);
        when(users.save(pending)).thenReturn(saved);
        when(saved.getId()).thenReturn(1L);
        var now = Instant.parse("2026-01-01T00:00:00Z");

        assertThatThrownBy(() -> adapter.createPending(pending, "test-digest", now, now.plusSeconds(30)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("one email verification mutation");
    }

    @Test
    void verificationCannotSucceedWhenChallengeWasNotConsumed() throws Exception {
        var jdbc = mock(JdbcTemplate.class);
        var users = mock(UserRepository.class);
        var adapter = new EmailVerificationRepositoryAdapter(jdbc, users);
        var now = Instant.parse("2026-01-01T00:00:00Z");
        var clock = Clock.fixed(now, ZoneOffset.UTC);
        var account = mock(ResultSet.class);
        when(account.getLong("id")).thenReturn(1L);
        when(account.getString("status")).thenReturn("ACTIVE");
        when(jdbc.query(anyString(), any(RowMapper.class), eq("fixture@example.com")))
                .thenAnswer(call -> List.of(call.<RowMapper<?>>getArgument(1).mapRow(account, 0)));
        var challenge = mock(ResultSet.class);
        when(challenge.getString("code_hash")).thenReturn("test-digest");
        when(challenge.getTimestamp("expires_at")).thenReturn(java.sql.Timestamp.from(now.plusSeconds(30)));
        when(jdbc.query(anyString(), any(RowMapper.class), eq(1L)))
                .thenAnswer(call -> List.of(call.<RowMapper<?>>getArgument(1).mapRow(challenge, 0)));
        when(jdbc.update("UPDATE users SET email_verified = TRUE WHERE id = ?", 1L)).thenReturn(1);

        assertThatThrownBy(() -> adapter.verify("fixture@example.com", "test-digest", clock, 5))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("one email verification mutation");
    }

    private static void mockAccount(JdbcTemplate jdbc, long id, String role) throws Exception {
        var row = mock(ResultSet.class);
        when(row.getString("status")).thenReturn("ACTIVE");
        when(row.getBoolean("email_verified")).thenReturn(true);
        when(row.getString("name")).thenReturn(role);
        when(jdbc.query(anyString(), any(RowMapper.class), eq(id)))
                .thenAnswer(call -> List.of(call.<RowMapper<?>>getArgument(1).mapRow(row, 0)));
    }
}
