package com.rushbook.reservation.scheduler;

import java.time.Clock;

import com.rushbook.reservation.config.ReservationProperties;
import com.rushbook.reservation.service.ExpiryService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.SchedulingConfigurer;
import org.springframework.scheduling.config.ScheduledTaskRegistrar;

/**
 * Timer entry point for expiry: every {@code poll-interval} after the previous pass ends (fixed
 * delay, so passes never overlap within one instance). Only calls the service, like a controller.
 * Disabled with {@code rushbook.reservation.expiry.enabled=false} (tests).
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "rushbook.reservation.expiry.enabled", havingValue = "true")
public class ExpiryPoller implements SchedulingConfigurer {

    private static final Logger log = LoggerFactory.getLogger(ExpiryPoller.class);

    private final ExpiryService expiryService;
    private final Clock clock;
    private final ReservationProperties properties;

    public ExpiryPoller(ExpiryService expiryService, Clock clock, ReservationProperties properties) {
        this.expiryService = expiryService;
        this.clock = clock;
        this.properties = properties;
    }

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        registrar.addFixedDelayTask(this::poll, properties.expiry().pollInterval());
    }

    void poll() {
        try {
            expiryService.expireDue(clock.instant());
        } catch (RuntimeException e) {
            // e.g. DB down: log and try again next interval; never kill the scheduler thread
            log.error("Expiry poll failed", e);
        }
    }
}
