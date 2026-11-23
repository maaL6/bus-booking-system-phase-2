package com.example.busbooking.config;

import com.example.busbooking.business.service.BookingWindow;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.Duration;

@Configuration
@EnableConfigurationProperties(BookingProperties.class)
public class TimeConfig {
    @Bean
    public Clock clock() { return Clock.systemUTC(); }

    @Bean
    public BookingWindow bookingWindow(Clock clock, BookingProperties properties) {
        return new BookingWindow(clock, properties.timeZone(), Duration.ofMinutes(properties.cutoffMinutes()));
    }
}
