package com.example.busbooking.exception;

import org.slf4j.Logger;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * The single definition of "the database is busy" (lock_timeout, statement_timeout or an exhausted
 * connection pool), answered with 503 SERVICE_BUSY both by {@link GlobalExceptionHandler} and by the
 * filter-level exception boundary. Any other data error stays a 500.
 */
public final class DatabaseBusy {
    public static final int STATUS = 503;
    public static final String CODE = "SERVICE_BUSY";
    public static final String MESSAGE = "Service is busy; retry shortly";
    public static final String RETRY_AFTER_SECONDS = "1";

    private DatabaseBusy() { }

    // Checks only the exception itself (and, for the PersistenceException rule, its direct cause) on purpose:
    // walking the whole cause chain would be too broad and could turn unrelated wrapped errors into 503.
    public static boolean matches(Throwable error) {
        return matchesItself(error) || matchesThroughCause(error);
    }

    /**
     * One WARN line for a request answered with 503, so operators can see lock, statement and pool timeouts.
     * Only the request method and path and exception class names are logged, never a message (which may carry
     * SQL or values), parameters, headers or the body.
     */
    public static void warn(Logger log, String method, String path, Throwable error) {
        if (!matchesItself(error) && matchesThroughCause(error)) {
            log.warn("{}: {} {} failed with {} caused by {}", CODE, method, path,
                    error.getClass().getName(), error.getCause().getClass().getName());
        } else {
            log.warn("{}: {} {} failed with {}", CODE, method, path, error.getClass().getName());
        }
    }

    private static boolean matchesItself(Throwable error) {
        // Spring Data repositories (and their fragments) translate timeouts to Spring's
        // PessimisticLockingFailureException / QueryTimeoutException, and a pool timeout when a transaction
        // starts to CannotCreateTransactionException. Native SQL run directly on the EntityManager (seat
        // reservation, idempotency insert) is not translated; Hibernate 7 reports it as:
        //  - lock_timeout (55P03): jakarta PessimisticLockException, or LockTimeoutException when the
        //    transaction is not marked for rollback;
        //  - statement_timeout (57014): jakarta QueryTimeoutException when the transaction is not marked for
        //    rollback, otherwise (as observed on PostgreSQL) a plain PersistenceException whose cause is
        //    org.hibernate.QueryTimeoutException. Only that cause qualifies; other PersistenceExceptions stay 500.
        return error instanceof PessimisticLockingFailureException
                || error instanceof QueryTimeoutException
                || error instanceof CannotCreateTransactionException
                || error instanceof jakarta.persistence.PessimisticLockException
                || error instanceof jakarta.persistence.LockTimeoutException
                || error instanceof jakarta.persistence.QueryTimeoutException;
    }

    private static boolean matchesThroughCause(Throwable error) {
        return (error instanceof jakarta.persistence.PersistenceException
                        && error.getCause() instanceof org.hibernate.QueryTimeoutException)
                || isPoolTimeoutOutsideTransaction(error);
    }

    /**
     * A repository call that runs outside a transaction takes its connection inside Hibernate, so an
     * exhausted pool (or a database that is down) is not a CannotCreateTransactionException but
     * DataAccessResourceFailureException -> org.hibernate JDBCConnectionException -> Hikari's
     * SQLTransientConnectionException. Only that exact chain qualifies: other resource failures, such as a
     * connection that breaks in the middle of a statement, stay 500.
     */
    private static boolean isPoolTimeoutOutsideTransaction(Throwable error) {
        return error instanceof DataAccessResourceFailureException
                && error.getCause() instanceof org.hibernate.exception.JDBCConnectionException acquire
                && acquire.getCause() instanceof java.sql.SQLTransientConnectionException;
    }
}
