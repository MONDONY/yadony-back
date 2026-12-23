package com.yadony.api.rewards.wheel.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.common.AuditService;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Deux administrateurs enregistrent la même section en même temps sur un vrai PostgreSQL : le verrou
 * consultatif les enchaîne, deux versions successives, aucune erreur. Les transactions sont réelles
 * (committées) : cette classe a son propre PostgreSQL embarqué et ne nettoie rien (les versions sont immuables).
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({WheelConfigService.class, AuditService.class, ObjectMapper.class, WheelConfigConcurrencyIT.CacheTestConfig.class})
@DisplayName("WheelConfig : deux enregistrements simultanés sur PostgreSQL")
class WheelConfigConcurrencyIT {

    @TestConfiguration
    static class CacheTestConfig {
        @Bean
        CacheManager cacheManager() {
            return new ConcurrentMapCacheManager("wheel-config");
        }
    }

    private static EmbeddedPostgres postgres;

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        if (postgres != null) {
            postgres.close();
        }
    }

    @DynamicPropertySource
    static void configurePostgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl("postgres", "postgres"));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "postgres");
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.enabled", () -> true);
    }

    @Autowired WheelConfigService service;
    @Autowired JdbcTemplate jdbc;

    @Test
    @DisplayName("deux fils, deux valeurs différentes : versions 1 et 2, aucune erreur")
    void twoThreadsGetTwoVersions() throws Exception {
        int rounds = 4;
        for (int round = 0; round < rounds; round++) {
            CountDownLatch start = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            List<Future<?>> results = new ArrayList<>();
            for (int t = 0; t < 2; t++) {
                int chances = 1 + round * 2 + t; // toujours deux valeurs distinctes entre elles et des précédentes
                results.add(pool.submit(() -> {
                    start.await();
                    service.update(WheelSection.GOLD, new GoldWheelConfig(true, chances, 4, 2, 18, 30,
                            GoldWheelConfig.defaults().prizes()), UUID.randomUUID());
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : results) {
                f.get(); // lève si un fil a eu une erreur (violation d'unicité, 409, 500)
            }
            pool.shutdown();
        }

        List<Integer> versions = jdbc.queryForList(
                "select version from reward_config_versions where section = 'gold' order by version", Integer.class);
        assertThat(versions).containsExactly(1, 2, 3, 4, 5, 6, 7, 8);
    }
}
