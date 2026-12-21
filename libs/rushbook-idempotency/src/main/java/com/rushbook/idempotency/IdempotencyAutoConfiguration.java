package com.rushbook.idempotency;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Registers {@link IdempotencyDao} and {@link IdempotencyService} for any service that adds this module.
 * Requires a {@link JdbcClient} and an {@link ObjectMapper}, which Spring Boot provides.
 */
@AutoConfiguration
public class IdempotencyAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    IdempotencyDao idempotencyDao(JdbcClient jdbc) {
        return new IdempotencyDao(jdbc);
    }

    @Bean
    @ConditionalOnMissingBean
    IdempotencyService idempotencyService(IdempotencyDao dao, ObjectMapper json) {
        return new IdempotencyService(dao, json);
    }
}
