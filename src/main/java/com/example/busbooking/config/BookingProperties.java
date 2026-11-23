package com.example.busbooking.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.ZoneId;

/**
 * @param timeZone      zone in which trip departure times are stored; must match the stored data
 * @param cutoffMinutes stop selling tickets this many minutes before departure (0 = until departure)
 */
@ConfigurationProperties("booking")
public record BookingProperties(
        @DefaultValue("Asia/Ho_Chi_Minh") ZoneId timeZone,
        @DefaultValue("0") long cutoffMinutes) {
}
