package com.yadony.api.auth;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Cadence des relances d'onboarding Stripe, jouée sur deux mois contre un vrai PostgreSQL.
 *
 * <p>Le test du planificateur simule le dépôt : il ne voyait pas que la requête rendait de
 * nouveau un compte déjà relancé deux fois, sept jours après la seconde relance. En prod, huit
 * voyageurs ont reçu plus de deux relances, jusqu'à huit pour l'un d'eux (relevé du 20/12/2026).
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@DisplayName("UserRepository.findStaleConnectOnboardings — deux relances au plus")
class UserRepositoryStaleConnectOnboardingsTest {

    private static final Duration FIRST_DELAY = Duration.ofDays(1);
    private static final Duration SECOND_DELAY = Duration.ofDays(7);
    private static final Duration TICK = Duration.ofHours(6);
    private static final Instant CREATED_AT = Instant.parse("2026-10-01T10:00:00Z");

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

    @Autowired private UserRepository repository;
    @Autowired private TestEntityManager em;

    @Test
    @DisplayName("onboarding abandonné : J+1, puis sept jours plus tard, puis plus rien")
    void abandonedOnboarding_isRemindedTwiceOnly() {
        UserEntity user = persist(StripeAccountStatus.PENDING_ONBOARDING, null);

        assertThat(remindersSentBetween(user, Duration.ZERO, Duration.ofDays(60)))
                .containsExactly(Duration.ofDays(1), Duration.ofDays(8));
    }

    @Test
    @DisplayName("compte repassé en attente après J+7 (pièce redemandée) : une seule relance")
    void accountPendingAgainLater_isRemindedOnce() {
        UserEntity user = persist(StripeAccountStatus.PENDING_ONBOARDING, null);

        assertThat(remindersSentBetween(user, Duration.ofDays(20), Duration.ofDays(60)))
                .containsExactly(Duration.ofDays(20));
    }

    @Test
    @DisplayName("compte déjà relancé au-delà de deux fois avant le correctif : plus jamais relancé")
    void accountAlreadyRemindedTooOften_isLeftAlone() {
        UserEntity user = persist(StripeAccountStatus.PENDING_ONBOARDING, CREATED_AT.plus(Duration.ofDays(50)));

        assertThat(remindersSentBetween(user, Duration.ofDays(50), Duration.ofDays(90))).isEmpty();
    }

    @Test
    @DisplayName("onboarding terminé : aucune relance")
    void completedOnboarding_isNeverReminded() {
        UserEntity user = persist(StripeAccountStatus.ONBOARDING_COMPLETE, null);

        assertThat(remindersSentBetween(user, Duration.ZERO, Duration.ofDays(60))).isEmpty();
    }

    /** Rejoue le planificateur à intervalle régulier ; rend l'âge du compte à chaque relance. */
    private List<Duration> remindersSentBetween(UserEntity user, Duration from, Duration to) {
        List<Duration> sentAt = new ArrayList<>();
        for (Duration age = from; age.compareTo(to) <= 0; age = age.plus(TICK)) {
            Instant now = CREATED_AT.plus(age);
            boolean due = repository
                    .findStaleConnectOnboardings(
                            now.minus(FIRST_DELAY), now.minus(SECOND_DELAY), SECOND_DELAY.toSeconds())
                    .stream().anyMatch(u -> u.getId().equals(user.getId()));
            if (due) {
                sentAt.add(age);
                user.setStripeOnboardingLastReminderAt(now);
                em.persistAndFlush(user);
            }
        }
        return sentAt;
    }

    private UserEntity persist(StripeAccountStatus status, Instant lastReminderAt) {
        UserEntity user = new UserEntity();
        user.setFirebaseUid("relance-" + UUID.randomUUID());
        user.setStripeAccountId("acct_" + UUID.randomUUID().toString().substring(0, 12));
        user.setStripeAccountStatus(status);
        user.setStripeAccountCreatedAt(CREATED_AT);
        user.setStripeOnboardingLastReminderAt(lastReminderAt);
        return em.persistAndFlush(user);
    }
}
