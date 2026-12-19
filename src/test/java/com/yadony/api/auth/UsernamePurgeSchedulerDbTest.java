package com.yadony.api.auth;

import com.yadony.api.config.ClockConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * La purge tourne sur le fil du planificateur, donc SANS transaction ambiante. Un test
 * {@code @DataJpaTest} ordinaire en ouvre une autour de chaque méthode et masque l'oubli :
 * en prod, la requête {@code @Modifying} levait « No EntityManager with actual transaction
 * available » chaque nuit à 03:15 (Sentry YADONY-BACK-PROD-P, du 24/11 au 19/12), et aucune
 * réservation n'a jamais été purgée. D'où {@code NOT_SUPPORTED} ici.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@Import({UsernamePurgeScheduler.class, ClockConfig.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DisplayName("Purge des identifiants libérés, hors transaction comme le planificateur")
class UsernamePurgeSchedulerDbTest {

    @Autowired private UsernamePurgeScheduler scheduler;
    @Autowired private ReleasedUsernameRepository released;

    private final String suffixe = UUID.randomUUID().toString().substring(0, 8);
    private final String expire = "purge-expire-" + suffixe;
    private final String recent = "purge-recent-" + suffixe;

    @AfterEach
    void nettoyer() {
        released.deleteAllById(List.of(expire, recent).stream().filter(released::existsById).toList());
    }

    @Test
    @DisplayName("purgeExpired ouvre sa transaction : réservation expirée retirée, récente gardée")
    void purgeHorsTransaction() {
        OffsetDateTime now = OffsetDateTime.now();
        released.saveAndFlush(new ReleasedUsernameEntity(
                expire, now.minus(UsernameService.RESERVATION).minusDays(1), UUID.randomUUID()));
        released.saveAndFlush(new ReleasedUsernameEntity(recent, now.minusDays(1), UUID.randomUUID()));

        assertThatCode(scheduler::purgeExpired).doesNotThrowAnyException();

        assertThat(released.existsById(expire)).isFalse();
        assertThat(released.existsById(recent)).isTrue();
    }
}
