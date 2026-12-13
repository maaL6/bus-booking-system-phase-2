package com.example.busbooking.business.consistency;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a read-only use case whose answer may lag the primary database by the replication delay
 * (public trip search, trip detail, location lookup).
 *
 * <p>When a read DataSource is configured ({@code DB_READ_URL}), a {@code @Transactional(readOnly = true)}
 * method carrying this annotation reads from the standby. Every other transaction, read-only or not,
 * reads from the primary, so a client always sees its own writes (a booking it just made, an account it
 * just registered, a row an admin just saved). Without a read DataSource the annotation has no effect.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface StandbyReadAllowed {
}
