package com.rushbook.reservation.support;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * One real Redis 7.4 for the whole test JVM (same image as Compose). Real Lua, real TTLs, no fakes.
 * {@code @ServiceConnection(name = "redis")} points Spring's Redis client at the container.
 * Tests never FLUSHALL: every test uses fresh event ids, so keys never collide.
 */
@TestConfiguration(proxyBeanMethods = false)
public class RedisTestcontainer {

    public static final int PORT = 6379;

    private static final GenericContainer<?> REDIS = newContainer();

    public static GenericContainer<?> newContainer() {
        return new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine")).withExposedPorts(PORT);
    }

    @Bean
    @ServiceConnection(name = "redis")
    GenericContainer<?> redisContainer() {
        return REDIS;
    }
}
