package com.rushbook.reservation.config;

import java.time.Clock;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * One UTC clock for the whole service. Business code asks this bean for "now" instead of calling
 * {@code Instant.now()} or MySQL {@code NOW()}, so tests can move time and the JVM's default time
 * zone can never leak into stored timestamps.
 */
@Configuration(proxyBeanMethods = false)
class TimeConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
