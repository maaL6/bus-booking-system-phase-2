package com.example.busbooking.gateway.edge;

import java.util.Optional;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * HSTS settings ({@code gateway.tls.*}, env {@code GATEWAY_HSTS_MAX_AGE_SECONDS}). HSTS is only ever
 * sent over a TLS connection. {@code includeSubDomains} is always part of it and {@code preload} never
 * is. A value of {@code 0} turns the header off: nothing is sent (never {@code max-age=0}), and one sent
 * by the backend is still removed. A negative or non-numeric value fails startup.
 *
 * @param hstsMaxAgeSeconds {@code max-age} in seconds; default one year
 */
@ConfigurationProperties("gateway.tls")
public record GatewayTlsProperties(@DefaultValue("31536000") long hstsMaxAgeSeconds) {

    public GatewayTlsProperties {
        if (hstsMaxAgeSeconds < 0) {
            throw new IllegalArgumentException("gateway.tls.hsts-max-age-seconds must be 0 or a positive number of "
                    + "seconds (0 turns HSTS off), but was " + hstsMaxAgeSeconds);
        }
    }

    /** The {@code Strict-Transport-Security} value to send over TLS, or empty when HSTS is turned off. */
    public Optional<String> hstsHeaderValue() {
        return hstsMaxAgeSeconds == 0 ? Optional.empty()
                : Optional.of("max-age=" + hstsMaxAgeSeconds + "; includeSubDomains");
    }
}
