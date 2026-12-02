package com.example.busbooking.security;

import com.example.busbooking.business.port.repository.UserRepository;
import com.example.busbooking.cache.AppCacheClient;
import com.example.busbooking.domain.enums.UserStatus;
import java.util.Objects;

public final class CurrentUserLoader {
    private final UserRepository users;
    private final AppCacheClient cache;

    public CurrentUserLoader(UserRepository users) {
        this(users, AppCacheClient.noop());
    }

    public CurrentUserLoader(UserRepository users, AppCacheClient cache) {
        this.users = Objects.requireNonNull(users, "users");
        this.cache = Objects.requireNonNull(cache, "cache");
    }

    public AuthenticatedPrincipal loadById(Long userId) {
        if (userId == null || userId <= 0) { throw new JwtAuthenticationException(); }
        return cache.loadPrincipal(userId, () -> {
            var user = users.findById(userId).orElseThrow(JwtAuthenticationException::new);
            if (user.getStatus() != UserStatus.ACTIVE || !user.isEmailVerified()
                    || user.getRole() == null || user.getRole().getName() == null) {
                throw new JwtAuthenticationException();
            }
            return new AuthenticatedPrincipal(user.getId(), user.getEmail(), user.getRole().getName());
        });
    }
}
