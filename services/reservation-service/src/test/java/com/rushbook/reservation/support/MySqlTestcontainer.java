package com.rushbook.reservation.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * One real MySQL 8.4 for the whole test JVM (no H2: the invariants live in MySQL features such as
 * generated columns, CHECK constraints and InnoDB row locks). Same server flags as Compose.
 * {@code @ServiceConnection} points Spring's DataSource at the container.
 */
@TestConfiguration(proxyBeanMethods = false)
public class MySqlTestcontainer {

    // static: every test context that imports this class shares one container (one start per run).
    // Only share it between contexts with the SAME Flyway locations: a schema migrated with the dev
    // seed fails Flyway validation in a context that does not know the seed (see DevSeedIT).
    private static final MySQLContainer<?> MYSQL = newContainer();

    public static MySQLContainer<?> newContainer() {
        return new MySQLContainer<>(DockerImageName.parse("mysql:8.4"))
                .withDatabaseName("rb_reservation")
                .withCommand("--transaction-isolation=READ-COMMITTED", "--default-time-zone=+00:00")
                .withUrlParam("connectionTimeZone", "UTC")
                .withUrlParam("forceConnectionTimeZoneToSession", "true");
    }

    @Bean
    @ServiceConnection
    MySQLContainer<?> mysqlContainer() {
        return MYSQL;
    }
}
