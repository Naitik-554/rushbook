package com.rushbook.data;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/**
 * Registers the shared {@link IdGenerator}. Spring Boot finds this class through
 * {@code META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports}, so a service
 * only adds the dependency; it does not need to component-scan {@code com.rushbook.data}.
 */
@AutoConfiguration
public class DataAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    IdGenerator idGenerator() {
        return new IdGenerator();
    }
}
