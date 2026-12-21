package com.rushbook.reservation.dao;

import static org.assertj.core.api.Assertions.assertThat;

import com.rushbook.data.JdbcTypes;
import java.util.Map;
import java.util.UUID;

import com.rushbook.reservation.support.MySqlTestcontainer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.MySQLContainer;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("dev")
@Import(DevSeedIT.OwnDatabase.class)
class DevSeedIT {

    /** Own container: the dev seed must not leak into the schema the other tests share. */
    @TestConfiguration(proxyBeanMethods = false)
    static class OwnDatabase {
        @Bean
        @ServiceConnection
        MySQLContainer<?> devSeedMysql() {
            return MySqlTestcontainer.newContainer();
        }
    }

    static final UUID DEV_EVENT = UUID.fromString("01940000-0000-7000-8000-0000000000e1");

    @Autowired
    JdbcClient jdbc;

    @Test
    void devProfile_onMigrate_seedsFiftyAvailableSeatsInSectionA() {
        Map<String, Object> summary = jdbc.sql("""
                        SELECT COUNT(*) AS seats,
                               SUM(status = 'AVAILABLE') AS available,
                               COUNT(DISTINCT section_id) AS sections,
                               SUM(price_minor) AS total_minor
                          FROM event_seats WHERE event_id = :event""")
                .param("event", JdbcTypes.toBytes(DEV_EVENT))
                .query().singleRow();

        assertThat(((Number) summary.get("seats")).intValue()).isEqualTo(50);
        assertThat(((Number) summary.get("available")).intValue()).isEqualTo(50);
        assertThat(((Number) summary.get("sections")).intValue()).isEqualTo(1);
        // rows A-B: 20 x 2,500.00 ; rows C-E: 30 x 1,500.00  (minor units)
        assertThat(((Number) summary.get("total_minor")).longValue()).isEqualTo(20 * 250_000L + 30 * 150_000L);
    }
}
