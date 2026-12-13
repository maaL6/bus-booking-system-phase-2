package com.example.busbooking.business.admission;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Admits concurrent calls of the annotated method one at a time per trip, before any database
 * connection is borrowed. Exactly one {@code Long} parameter must carry {@link AdmissionTripId}; the
 * application refuses to start otherwise, so renaming the method or reordering its parameters can never
 * silently switch admission off. Calls beyond the configured queue length or wait time are refused with
 * {@code ServiceBusyException}.
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface TripAdmission {
}
