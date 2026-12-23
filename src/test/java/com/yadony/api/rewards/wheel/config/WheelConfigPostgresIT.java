package com.yadony.api.rewards.wheel.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.common.AuditLogEntity;
import com.yadony.api.common.AuditLogRepository;
import com.yadony.api.common.AuditService;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Sur un PostgreSQL embarqué avec le vrai Flyway (V443) : {@code ddl-auto=validate} fait échouer le contexte
 * au moindre écart entre l'entité et la table, le jsonb se relit, le verrou consultatif passe, une version
 * ne peut ni changer ni disparaître, ni se répéter.
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({WheelConfigService.class, AuditService.class, ObjectMapper.class, WheelConfigPostgresIT.CacheTestConfig.class})
@DisplayName("WheelConfig : migration V443, jsonb, verrou consultatif, versions immuables")
class WheelConfigPostgresIT {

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
    @Autowired RewardConfigVersionRepository repository;
    @Autowired AuditLogRepository auditLogRepository;
    @Autowired TestEntityManager em;
    @Autowired JdbcTemplate jdbc;
    @Autowired CacheManager cacheManager;

    @BeforeEach
    void clearCache() {
        cacheManager.getCache("wheel-config").clear();
    }

    private static GoldWheelConfig gold(int chances) {
        return new GoldWheelConfig(true, chances, 4, 2, 18, 30, GoldWheelConfig.defaults().prizes());
    }

    @Test
    @DisplayName("la migration ne sème aucune version : les valeurs par défaut s'appliquent, roues éteintes")
    void noSeedMeansDefaults() {
        assertThat(jdbc.queryForObject("select count(*) from reward_config_versions", Integer.class)).isZero();
        assertThat(service.normal().active()).isFalse();
        assertThat(service.gold().active()).isFalse();
        assertThat(service.versionId(WheelSection.NORMAL)).isNull();
    }

    @Test
    @DisplayName("update : verrou consultatif pris, versions 1 puis 2, jsonb relu avec ses montants, audit écrit")
    void updatesVersionsAndRereadsJsonb() {
        UUID admin = UUID.randomUUID();

        service.update(WheelSection.GOLD, gold(5), admin);
        em.flush();
        UUID first = repository.findFirstBySectionOrderByVersionDesc("gold").orElseThrow().getId();
        service.update(WheelSection.GOLD, gold(6), admin);
        em.flush();
        em.clear();
        cacheManager.getCache("wheel-config").clear();

        RewardConfigVersionEntity latest = repository.findFirstBySectionOrderByVersionDesc("gold").orElseThrow();
        assertThat(latest.getVersion()).isEqualTo(2);
        assertThat(latest.getCreatedBy()).isEqualTo(admin);
        assertThat(latest.getId()).isNotEqualTo(first);
        assertThat(service.versionId(WheelSection.GOLD)).isEqualTo(latest.getId());
        GoldWheelConfig read = service.gold();
        assertThat(read.chances()).isEqualTo(6);
        assertThat(read.prizes()).hasSize(5);
        assertThat(read.prizes().get(0).amount()).isEqualByComparingTo("1.00");
        assertThat(read.prizes().get(0).id()).isEqualTo(GoldWheelConfig.defaults().prizes().get(0).id());
        assertThat(jdbc.queryForObject("select config -> 'value' ->> 'chances' from reward_config_versions "
                + "where section = 'gold' and version = 2", String.class)).isEqualTo("6");

        List<AuditLogEntity> audits = auditLogRepository.findAll().stream()
                .filter(e -> "WHEEL_CONFIG_UPDATED".equals(e.getAction())).toList();
        assertThat(audits).hasSize(2);
        assertThat(audits).allSatisfy(a -> assertThat(a.getActorId()).isEqualTo(admin));
    }

    @Test
    @DisplayName("sections en tableau : objectifs et pays relus depuis le jsonb")
    void arraySectionsRoundTrip() {
        service.update(WheelSection.OBJECTIVES, List.of(new ObjectiveConfig(ObjectiveType.PARCEL_SENT, 7, true)),
                UUID.randomUUID());
        service.update(WheelSection.COUNTRIES, List.of(CountryConfig.of("225", true)), UUID.randomUUID());
        em.flush();
        em.clear();
        cacheManager.getCache("wheel-config").clear();

        assertThat(service.objectives()).containsExactly(new ObjectiveConfig(ObjectiveType.PARCEL_SENT, 7, true));
        assertThat(service.countries()).containsExactly(
                new CountryConfig("225", "CI", true, LegalStatus.AUTHORIZATION_REQUIRED));
    }

    // Une requête refusée par Postgres abandonne la transaction du test : une seule par test.

    @Test
    @DisplayName("une version écrite ne peut pas être modifiée (trigger)")
    void versionsCannotBeUpdated() {
        service.update(WheelSection.GOLD, gold(5), UUID.randomUUID());
        em.flush();

        assertThatThrownBy(() -> jdbc.update("update reward_config_versions set version = 9"))
                .hasMessageContaining("immuables");
    }

    @Test
    @DisplayName("une version écrite ne peut pas être supprimée (trigger)")
    void versionsCannotBeDeleted() {
        service.update(WheelSection.GOLD, gold(5), UUID.randomUUID());
        em.flush();

        assertThatThrownBy(() -> jdbc.update("delete from reward_config_versions"))
                .hasMessageContaining("immuables");
    }

    @Test
    @DisplayName("la table refuse deux fois la même version d'une section")
    void rejectsDuplicateVersion() {
        jdbc.update("insert into reward_config_versions (id, section, version, config) values (?, 'normal', 1, '{}'::jsonb)",
                UUID.randomUUID());

        assertThatThrownBy(() -> jdbc.update(
                "insert into reward_config_versions (id, section, version, config) values (?, 'normal', 1, '{}'::jsonb)",
                UUID.randomUUID())).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("la table refuse une section inconnue")
    void rejectsUnknownSection() {
        assertThatThrownBy(() -> jdbc.update(
                "insert into reward_config_versions (id, section, version, config) values (?, 'inconnue', 1, '{}'::jsonb)",
                UUID.randomUUID())).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("deux enregistrements identiques de suite : une seule version")
    void identicalUpdateWritesOnce() {
        GoldWheelConfig same = gold(5);
        service.update(WheelSection.GOLD, same, UUID.randomUUID());
        em.flush();
        service.update(WheelSection.GOLD, same, UUID.randomUUID());
        em.flush();

        assertThat(jdbc.queryForObject("select count(*) from reward_config_versions where section = 'gold'",
                Integer.class)).isEqualTo(1);
    }
}
