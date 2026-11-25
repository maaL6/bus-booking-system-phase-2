package com.example.busbooking.data.adapter;

import com.example.busbooking.business.port.repository.UserRepository;
import com.example.busbooking.data.mapper.BookingPersistenceMapper;
import com.example.busbooking.data.mapper.TripPersistenceMapper;
import com.example.busbooking.data.mapper.UserPersistenceMapper;
import com.example.busbooking.data.repository.SpringDataUserRepository;
import com.example.busbooking.domain.enums.UserStatus;
import jakarta.persistence.EntityManager;
import com.example.busbooking.data.repository.SpringDataTripRepository;
import com.example.busbooking.data.repository.SpringDataBookingRepository;
import com.example.busbooking.domain.enums.BookingStatus;
import com.example.busbooking.domain.enums.RoleName;
import com.example.busbooking.domain.model.User;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MutationRowCountTest {
    private static final String EMAIL = "fixture@example.com";
    private static final String DIGEST = "test-digest";
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant EXPIRES_AT = NOW.plusSeconds(30);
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
    void profileZeroRowUpdateDoesNotReturnAnUnchangedAccount() {
        var repository = mock(SpringDataUserRepository.class);
        var mapper = mock(UserPersistenceMapper.class);
        var adapter = new UserRepositoryAdapter(repository, mapper, mock(EntityManager.class));
        when(repository.updateProfile(1L, "Fixture Name", "0901234567", UserStatus.ACTIVE)).thenReturn(0);

        assertThat(adapter.updateProfile(1L, "Fixture Name", "0901234567")).isEmpty();
        verify(repository).updateProfile(1L, "Fixture Name", "0901234567", UserStatus.ACTIVE);
        verify(repository, never()).findById(1L);
        verifyNoInteractions(mapper);
    }

    @Test
    void seatUpdateOnlySucceedsForExactlyOneAffectedRow() {
        var repository = mock(SpringDataTripRepository.class);
        var mapper = mock(TripPersistenceMapper.class);
        var adapter = new TripRepositoryAdapter(repository, mapper);
        when(repository.updateAvailableSeats(1L, -2)).thenReturn(0, 2, 1);

        assertThat(adapter.updateAvailableSeats(1L, -2)).isFalse();
        assertThat(adapter.updateAvailableSeats(1L, -2)).isFalse();
        assertThat(adapter.updateAvailableSeats(1L, -2)).isTrue();
        verifyNoInteractions(mapper);
    }

    @Test
    void roleUpdateCannotReturnAnUnchangedAccountAsSuccess() throws Exception {
        for (int affected : new int[]{0, 2}) {
            var jdbc = mock(JdbcTemplate.class);
            var users = mock(UserRepository.class);
            var adapter = new RoleManagementRepositoryAdapter(jdbc, users);
            mockAccount(jdbc, 1L, "SUPER_ADMIN");
            mockAccount(jdbc, 2L, "USER");
            when(jdbc.queryForList(anyString(), eq(Long.class), eq("ADMIN"))).thenReturn(List.of(3L));
            when(jdbc.update("UPDATE users SET role_id = ? WHERE id = ?", 3L, 2L)).thenReturn(affected);

            assertThatThrownBy(() -> adapter.changeRole(1L, 2L, RoleName.ADMIN))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("one role update");
            verify(jdbc).update("UPDATE users SET role_id = ? WHERE id = ?", 3L, 2L);
            verifyNoInteractions(users);
        }
    }

    @Test
    void pendingAccountCannotSucceedWhenChallengeWasNotInserted() {
        for (int affected : new int[]{0, 2}) {
            var jdbc = mock(JdbcTemplate.class);
            var users = mock(UserRepository.class);
            var adapter = new EmailVerificationRepositoryAdapter(jdbc, users);
            var pending = mock(User.class);
            when(pending.getId()).thenReturn(null);
            var saved = mock(User.class);
            when(users.save(pending)).thenReturn(saved);
            when(saved.getId()).thenReturn(1L);
            when(jdbc.update(contains("INSERT INTO email_verifications"), eq(1L), eq(DIGEST),
                    eq(Timestamp.from(NOW)), eq(Timestamp.from(EXPIRES_AT)))).thenReturn(affected);

            assertThatThrownBy(() -> adapter.createPending(pending, DIGEST, NOW, EXPIRES_AT))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("one email verification mutation");
            verify(jdbc).update(contains("INSERT INTO email_verifications"), eq(1L), eq(DIGEST),
                    eq(Timestamp.from(NOW)), eq(Timestamp.from(EXPIRES_AT)));
        }
    }

    @Test
    void verificationCannotSucceedWhenChallengeWasNotConsumed() throws Exception {
        for (int affected : new int[]{0, 2}) {
            var jdbc = mock(JdbcTemplate.class);
            var users = mock(UserRepository.class);
            var adapter = new EmailVerificationRepositoryAdapter(jdbc, users);
            mockPendingChallenge(jdbc);
            when(jdbc.update("UPDATE users SET email_verified = TRUE WHERE id = ?", 1L)).thenReturn(1);
            when(jdbc.update("DELETE FROM email_verifications WHERE user_id = ?", 1L)).thenReturn(affected);

            assertUnexpectedOtpMutation(() -> adapter.verify(EMAIL, DIGEST, Clock.fixed(NOW, ZoneOffset.UTC), 5));
            verify(jdbc).update("DELETE FROM email_verifications WHERE user_id = ?", 1L);
        }
    }

    @Test
    void verificationCannotConsumeChallengeWhenAccountWasNotUpdated() throws Exception {
        for (int affected : new int[]{0, 2}) {
            var jdbc = mock(JdbcTemplate.class);
            var adapter = new EmailVerificationRepositoryAdapter(jdbc, mock(UserRepository.class));
            mockPendingChallenge(jdbc);
            when(jdbc.update("UPDATE users SET email_verified = TRUE WHERE id = ?", 1L)).thenReturn(affected);

            assertUnexpectedOtpMutation(() -> adapter.verify(EMAIL, DIGEST, Clock.fixed(NOW, ZoneOffset.UTC), 5));
            verify(jdbc, never()).update("DELETE FROM email_verifications WHERE user_id = ?", 1L);
        }
    }

    @Test
    void wrongCodeCannotSilentlyLoseItsAttemptCount() throws Exception {
        for (int affected : new int[]{0, 2}) {
            var jdbc = mock(JdbcTemplate.class);
            var adapter = new EmailVerificationRepositoryAdapter(jdbc, mock(UserRepository.class));
            mockPendingChallenge(jdbc);
            String increment = "UPDATE email_verifications SET failed_attempts = failed_attempts + 1 WHERE user_id = ?";
            when(jdbc.update(increment, 1L)).thenReturn(affected);

            assertUnexpectedOtpMutation(() -> adapter.verify(EMAIL, "wrong-digest", Clock.fixed(NOW, ZoneOffset.UTC), 5));
            verify(jdbc).update(increment, 1L);
            verify(jdbc, never()).update("UPDATE users SET email_verified = TRUE WHERE id = ?", 1L);
        }
    }

    @Test
    void resendCannotReportReplacementWhenNoChallengeWasWritten() throws Exception {
        for (int affected : new int[]{0, 2}) {
            var jdbc = mock(JdbcTemplate.class);
            var adapter = new EmailVerificationRepositoryAdapter(jdbc, mock(UserRepository.class));
            mockPendingChallenge(jdbc);
            Instant resentAt = NOW.plusSeconds(60);
            Instant replacementExpiry = resentAt.plusSeconds(30);
            when(jdbc.update(contains("ON CONFLICT (user_id)"), eq(1L), eq("replacement-digest"),
                    eq(Timestamp.from(resentAt)), eq(Timestamp.from(replacementExpiry)))).thenReturn(affected);

            assertUnexpectedOtpMutation(() -> adapter.replace(EMAIL, "replacement-digest", resentAt,
                    replacementExpiry, Duration.ofSeconds(60)));
            verify(jdbc).update(contains("ON CONFLICT (user_id)"), eq(1L), eq("replacement-digest"),
                    eq(Timestamp.from(resentAt)), eq(Timestamp.from(replacementExpiry)));
        }
    }

    private static void assertUnexpectedOtpMutation(Runnable mutation) {
        assertThatThrownBy(mutation::run)
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("one email verification mutation");
    }

    private static void mockPendingChallenge(JdbcTemplate jdbc) throws Exception {
        var account = mock(ResultSet.class);
        when(account.getLong("id")).thenReturn(1L);
        when(account.getString("status")).thenReturn("ACTIVE");
        when(jdbc.query(anyString(), any(RowMapper.class), eq(EMAIL)))
                .thenAnswer(call -> List.of(call.<RowMapper<?>>getArgument(1).mapRow(account, 0)));
        var challenge = mock(ResultSet.class);
        when(challenge.getString("code_hash")).thenReturn(DIGEST);
        when(challenge.getTimestamp("sent_at")).thenReturn(Timestamp.from(NOW));
        when(challenge.getTimestamp("expires_at")).thenReturn(Timestamp.from(EXPIRES_AT));
        when(jdbc.query(anyString(), any(RowMapper.class), eq(1L)))
                .thenAnswer(call -> List.of(call.<RowMapper<?>>getArgument(1).mapRow(challenge, 0)));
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
