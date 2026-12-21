package com.rushbook.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rushbook.data.IdGenerator;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Registers {@link OutboxDao} and {@link OutboxWriter}. Spring's transaction auto-configuration proxies
 * the writer because of its {@code @Transactional}, so {@code MANDATORY} is enforced on these beans too.
 */
@AutoConfiguration
public class OutboxAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    OutboxDao outboxDao(JdbcClient jdbc) {
        return new OutboxDao(jdbc);
    }

    @Bean
    @ConditionalOnMissingBean
    OutboxWriter outboxWriter(OutboxDao dao, IdGenerator ids, ObjectMapper json) {
        return new OutboxWriter(dao, ids, json);
    }
}
