package com.example.busbooking.security;

import com.example.busbooking.business.port.security.PasswordHasher;
import com.example.busbooking.domain.exception.InvalidAuthInputException;
import com.example.busbooking.domain.exception.ServiceBusyException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;

@Component
public class BCryptPasswordHasher implements PasswordHasher {
    private static final Pattern BCRYPT_HASH = Pattern.compile("\\A\\$2[aby]\\$(0[4-9]|[12][0-9]|3[01])\\$[./A-Za-z0-9]{53}\\z");
    private final PasswordEncoder encoder;
    private final Semaphore permits;
    private final long acquireTimeoutMs;
    private final boolean bulkheadEnabled;

    public BCryptPasswordHasher(PasswordEncoder encoder) {
        this(encoder, 4, 100L, true);
    }

    @Autowired
    public BCryptPasswordHasher(
            PasswordEncoder encoder,
            @Value("${auth.bcrypt.max-concurrent:4}") int maxConcurrent,
            @Value("${auth.bcrypt.acquire-timeout-ms:100}") long acquireTimeoutMs,
            @Value("${auth.bcrypt.bulkhead-enabled:true}") boolean bulkheadEnabled) {
        if (maxConcurrent < 1) {
            throw new IllegalArgumentException("auth.bcrypt.max-concurrent must be at least 1");
        }
        if (acquireTimeoutMs < 0) {
            throw new IllegalArgumentException("auth.bcrypt.acquire-timeout-ms must not be negative");
        }
        this.encoder = encoder;
        this.permits = new Semaphore(maxConcurrent, true);
        this.acquireTimeoutMs = acquireTimeoutMs;
        this.bulkheadEnabled = bulkheadEnabled;
    }

    @Override
    public String hash(String rawPassword) {
        if (!validLength(rawPassword)) {
            throw new InvalidAuthInputException("password", "Password must contain 1 to 72 UTF-8 bytes");
        }
        return withBulkhead(() -> encoder.encode(rawPassword));
    }

    @Override
    public boolean matches(String rawPassword, String passwordHash) {
        // Reject malformed hashes before passing them to an encoder that may log the hash, and before taking a slot.
        if (!validLength(rawPassword) || passwordHash == null || !BCRYPT_HASH.matcher(passwordHash).matches()) {
            return false;
        }
        return withBulkhead(() -> encoder.matches(rawPassword, passwordHash));
    }

    private <T> T withBulkhead(Supplier<T> work) {
        if (!bulkheadEnabled) {
            return work.get();
        }
        boolean acquired = false;
        try {
            acquired = permits.tryAcquire(acquireTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ServiceBusyException("bcrypt");
        }
        if (!acquired) {
            throw new ServiceBusyException("bcrypt");
        }
        try {
            return work.get();
        } finally {
            permits.release();
        }
    }

    private boolean validLength(String value) {
        return value != null && !value.isEmpty()
                && value.getBytes(StandardCharsets.UTF_8).length <= 72;
    }
}
