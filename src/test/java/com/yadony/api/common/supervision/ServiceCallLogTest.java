package com.yadony.api.common.supervision;

import com.yadony.api.common.supervision.ServiceHealth.State;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class ServiceCallLogTest {

    private static final Instant T0 = Instant.parse("2030-01-15T10:00:00Z");
    private final ServiceCallLog log = new ServiceCallLog();

    private State state(ObservedService service, Instant now) {
        return log.health(service, now).state();
    }

    @Test
    @DisplayName("sans appel récent, l'état est inconnu, jamais « en marche »")
    void unknownWithoutCalls() {
        assertThat(state(ObservedService.STRIPE, T0)).isEqualTo(State.UNKNOWN);
        log.success(ObservedService.STRIPE, 80, false, T0);
        assertThat(state(ObservedService.STRIPE, T0)).isEqualTo(State.UP);

        ServiceHealth later = log.health(ObservedService.STRIPE, T0.plus(Duration.ofMinutes(16)));
        assertThat(later.state()).isEqualTo(State.UNKNOWN);
        assertThat(later.averageMs()).isNull();
        assertThat(later.totalCalls()).isEqualTo(1);
        assertThat(later.lastCallAt()).isEqualTo(T0);
    }

    @Test
    @DisplayName("un échec rend instable, deux de suite mettent en panne, un succès relève")
    void failuresThenRecovery() {
        log.success(ObservedService.STRIPE, 80, false, T0);
        log.failure(ObservedService.STRIPE, 90, false, "503", "req-1", T0);
        assertThat(state(ObservedService.STRIPE, T0)).isEqualTo(State.UNSTABLE);

        log.failure(ObservedService.STRIPE, 90, false, "503", "req-2", T0);
        assertThat(state(ObservedService.STRIPE, T0)).isEqualTo(State.DOWN);

        log.success(ObservedService.STRIPE, 80, false, T0);
        assertThat(state(ObservedService.STRIPE, T0)).isEqualTo(State.UNSTABLE);

        Instant later = T0.plus(Duration.ofMinutes(6));
        log.success(ObservedService.STRIPE, 80, false, later);
        assertThat(state(ObservedService.STRIPE, later)).isEqualTo(State.UP);
        ServiceHealth health = log.health(ObservedService.STRIPE, later);
        assertThat(health.recentFailures()).isEqualTo(2);
        assertThat(health.lastFailureCode()).isEqualTo("503");
        assertThat(health.lastFailureAt()).isEqualTo(T0);
    }

    @Test
    void slowWhenAverageIsHigh() {
        log.success(ObservedService.DATABASE, 900, false, T0);
        assertThat(state(ObservedService.DATABASE, T0)).isEqualTo(State.SLOW);
    }

    @Test
    @DisplayName("une vérification compte pour l'état, pas dans l'activité affichée")
    void probesAreNotActivity() {
        log.success(ObservedService.STORAGE, 40, true, T0);
        ServiceHealth health = log.health(ObservedService.STORAGE, T0);
        assertThat(health.state()).isEqualTo(State.UP);
        assertThat(health.totalCalls()).isZero();
        assertThat(health.recentCalls()).isZero();
        assertThat(health.averageMs()).isEqualTo(40);
    }

    @Test
    @DisplayName("une longue panne vue par les vérifications ne fait qu'une ligne")
    void repeatedProbeFailuresLogOnce() {
        for (int i = 0; i < 5; i++) {
            log.failure(ObservedService.STORAGE, 40, true, "403", null, T0.plusSeconds(30L * i));
        }
        assertThat(log.recentErrors()).hasSize(1);
        assertThat(state(ObservedService.STORAGE, T0.plusSeconds(120))).isEqualTo(State.DOWN);
    }

    @Test
    @DisplayName("le serveur n'est instable qu'au-delà d'un nombre ET d'une part d'erreurs")
    void serverNeedsRate() {
        for (int i = 0; i < 200; i++) {
            log.success(ObservedService.SERVER, 20, false, T0);
        }
        for (int i = 0; i < 6; i++) {
            log.serverError(20, "IllegalStateException", null, "GET", "/bids/me", 500, T0);
        }
        assertThat(state(ObservedService.SERVER, T0)).isEqualTo(State.UP);
        for (int i = 0; i < 20; i++) {
            log.serverError(20, "IllegalStateException", null, "GET", "/bids/me", 500, T0);
        }
        assertThat(state(ObservedService.SERVER, T0)).isEqualTo(State.UNSTABLE);
    }

    @Test
    @DisplayName("la panne d'un service et le 500 de la même requête font une seule ligne")
    void mergesServiceFailureAndServerError() {
        log.failure(ObservedService.EMAIL, 40, false, "403", "req-1", T0);
        log.serverError(60, "YadonyBusinessException", "req-1", "POST", "/auth/email-otp", 503, T0);
        log.serverError(60, "NullPointerException", "req-2", "GET", "/bids/{bidId}", 500, T0);

        assertThat(log.recentErrors()).hasSize(2);
        ServiceError server = log.recentErrors().get(0);
        assertThat(server.service()).isEqualTo(ObservedService.SERVER);
        assertThat(server.code()).isEqualTo("NullPointerException");
        ServiceError email = log.recentErrors().get(1);
        assertThat(email.service()).isEqualTo(ObservedService.EMAIL);
        assertThat(email.route()).isEqualTo("/auth/email-otp");
        assertThat(email.httpStatus()).isEqualTo(503);
    }

    @Test
    void keepsLastHundredErrorsAndCleansCodes() {
        for (int i = 0; i < 130; i++) {
            log.serverError(1, "E" + i, null, "GET", "/x", 500, T0);
        }
        assertThat(log.recentErrors()).hasSize(ServiceCallLog.MAX_ERRORS);
        assertThat(log.recentErrors().get(0).code()).isEqualTo("E129");

        log.failure(ObservedService.STRIPE, 1, false, "a b<script>" + "x".repeat(80), null, T0);
        assertThat(log.recentErrors().get(0).code()).startsWith("a_b_script_").hasSize(60);
        log.failure(ObservedService.STRIPE, 1, false, " ", null, T0);
        assertThat(log.recentErrors().get(0).code()).isEqualTo("UNKNOWN");
    }
}
