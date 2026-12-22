package com.yadony.api.rewards;

import com.yadony.api.common.AuditLogEntity;
import com.yadony.api.common.AuditLogRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.rewards.ReferralTerms;
import com.yadony.api.promo.PromoDiscountKind;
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

import java.math.BigDecimal;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Sur un PostgreSQL embarqué avec le vrai Flyway (V442) : la ligne initiale porte les valeurs historiques,
 * {@code ddl-auto=validate} fait échouer le contexte au moindre écart entre l'entité et la table, la
 * contrainte {@code id = 1} interdit une seconde ligne et le verrou {@code FOR UPDATE} passe en base.
 * Chaque test est transactionnel et annulé : la ligne initiale reste intacte d'un test à l'autre.
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({RewardSettingsService.class, AuditService.class, RewardSettingsPostgresIT.CacheTestConfig.class})
@DisplayName("RewardSettings : migration V442, ligne unique, verrou, audit")
class RewardSettingsPostgresIT {

    @TestConfiguration
    static class CacheTestConfig {
        @Bean
        CacheManager cacheManager() {
            return new ConcurrentMapCacheManager("reward-settings");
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

    @Autowired RewardSettingsService service;
    @Autowired RewardSettingsRepository repository;
    @Autowired AuditLogRepository auditLogRepository;
    @Autowired TestEntityManager em;
    @Autowired JdbcTemplate jdbc;
    @Autowired CacheManager cacheManager;

    /** Le cache survit au rollback du test précédent (l'éviction n'a lieu qu'après un vrai commit). */
    @BeforeEach
    void clearCache() {
        cacheManager.getCache("reward-settings").clear();
    }

    @Test
    @DisplayName("la ligne initiale porte les valeurs historiques : 5,00 EUR, 5 %, 5 %, 6 mois, 50 filleuls, budget nul, alerte 80")
    void migrationSeedsHistoricalValues() {
        ReferralTerms terms = service.current();

        assertThat(terms.walletAmount()).isEqualByComparingTo("5.00");
        assertThat(terms.walletCurrency()).isEqualTo("EUR");
        assertThat(terms.discountKind()).isEqualTo(PromoDiscountKind.PRICE_PERCENT);
        assertThat(terms.discountPercent()).isEqualTo(5);
        assertThat(terms.welcomePercent()).isEqualTo(5);
        assertThat(terms.codeValidityMonths()).isEqualTo(6);
        assertThat(terms.maxRewardedReferees()).isEqualTo(50);
        RewardSettingsEntity row = service.get();
        assertThat(row.getFeeDiscountEnabled()).isFalse();
        assertThat(row.getMonthlyBudgetEur()).isNull();
        assertThat(row.getBudgetAlertPercent()).isEqualTo(80);
    }

    @Test
    @DisplayName("la table n'accepte qu'une ligne (id = 1)")
    void tableRejectsASecondRow() {
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO reward_settings (id, wallet_amount, discount_percent, welcome_percent,
                    code_validity_months, max_rewarded_referees, fee_discount_enabled, budget_alert_percent, updated_at)
                VALUES (2, 5.00, 5, 5, 6, 50, false, 80, now())"""))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("update : persiste, verrouille la ligne et écrit une entrée audit_log REWARD_SETTINGS_UPDATED")
    void updatePersistsAndAudits() {
        UUID admin = UUID.randomUUID();

        service.update(new RewardSettingsUpdate(new BigDecimal("7.50"), 100, 10, 12, 100, true,
                new BigDecimal("300"), 90), admin);
        em.flush();
        em.clear();

        RewardSettingsEntity row = repository.findById(RewardSettingsEntity.SINGLETON_ID).orElseThrow();
        assertThat(row.getWalletAmount()).isEqualByComparingTo("7.50");
        assertThat(row.getDiscountPercent()).isEqualTo(100);
        assertThat(row.getFeeDiscountEnabled()).isTrue();
        assertThat(row.getMonthlyBudgetEur()).isEqualByComparingTo("300");
        assertThat(row.getUpdatedBy()).isEqualTo(admin);
        assertThat(service.current().discountKind()).isEqualTo(PromoDiscountKind.COMMISSION_PERCENT);

        AuditLogEntity entry = auditLogRepository.findAll().stream()
                .filter(e -> "REWARD_SETTINGS_UPDATED".equals(e.getAction())).findFirst().orElseThrow();
        assertThat(entry.getActorId()).isEqualTo(admin);
        assertThat(entry.getEntityId()).isEqualTo(RewardSettingsService.AUDIT_ENTITY_ID);
    }
}
