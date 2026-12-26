package com.yadony.api.common.supervision;

import com.yadony.api.common.supervision.ExchangeLog.Exchange;
import com.yadony.api.common.supervision.ExchangeView.Result;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ExchangeLogTest {

    private static final Instant T0 = Instant.parse("2030-01-15T10:00:00Z");
    private static final long MS = 1_000_000;

    private final ExchangeLog log = new ExchangeLog();

    private static Exchange exchange(ExchangeOrigin caller) {
        return new Exchange("req", caller, T0, 0);
    }

    private Exchange done(String method, String route, int status) {
        Exchange e = exchange(ExchangeOrigin.APP);
        log.finish(e, method, route, status, 30);
        return e;
    }

    private ExchangeView only(boolean everything) {
        List<ExchangeView> all = log.changedSince(0, everything);
        assertThat(all).hasSize(1);
        return all.get(0);
    }

    @Test
    @DisplayName("200 lectures et plus ne chassent aucune action")
    void readingsNeverPushActionsOut() {
        done("POST", "/bids/checkout", 200);
        for (int i = 0; i < ExchangeLog.MAX_OTHERS + 50; i++) {
            done("GET", "/bids/me", 200);
        }
        assertThat(only(false).kind()).isEqualTo(ExchangeKind.CARD_PAYMENT);
        assertThat(log.changedSince(0, true)).hasSize(ExchangeLog.MAX_READ);
    }

    @Test
    void keepsLastActions() {
        for (int i = 0; i < ExchangeLog.MAX_ACTIONS + 5; i++) {
            done("POST", "/announcements", 201);
        }
        List<ExchangeView> read = log.changedSince(0, false);
        assertThat(read).hasSize(ExchangeLog.MAX_READ);
        assertThat(read.get(0).id()).isEqualTo(ExchangeLog.MAX_ACTIONS + 5);
    }

    @Test
    @DisplayName("une erreur 5xx est montrée avec les actions, même sur une route hors liste")
    void failuresAreAlwaysShown() {
        done("GET", "/bids/{bidId}", 500);
        ExchangeView view = only(false);
        assertThat(view.kind()).isNull();
        assertThat(view.result()).isEqualTo(Result.FAILED);
        assertThat(view.origin()).isEqualTo(ExchangeOrigin.APP);
    }

    @Test
    @DisplayName("refus normal, terminé, incomplet : trois résultats distincts")
    void results() {
        done("POST", "/bids/checkout", 402);
        assertThat(only(false).result()).isEqualTo(Result.REFUSED);

        Exchange e = done("POST", "/announcements", 201);
        assertThat(log.changedSince(1, false).get(0).result()).isEqualTo(Result.DONE);
        log.step(e, ObservedService.NOTIFICATIONS, 5, "UNAUTHENTICATED", 60 * MS);
        ExchangeView view = log.changedSince(2, false).get(0);
        assertThat(view.result()).isEqualTo(Result.INCOMPLETE);
        assertThat(view.steps().get(0).deferred()).isTrue();
        assertThat(view.steps().get(0).startMs()).isEqualTo(55);
    }

    @Test
    @DisplayName("plusieurs appels au même service font une étape, dans l'ordre des passages")
    void mergesCallsToSameService() {
        Exchange e = exchange(ExchangeOrigin.APP);
        log.step(e, ObservedService.STORAGE, 10, null, 12 * MS);
        log.step(e, ObservedService.STRIPE, 4, null, 20 * MS);
        log.step(e, ObservedService.STORAGE, 6, "503", 30 * MS);
        log.step(e, ObservedService.STORAGE, 1, null, 32 * MS);
        e.countSql();
        log.finish(e, "POST", "/bids/photos", 200, 40);

        ExchangeView view = only(false);
        assertThat(view.sqlCount()).isEqualTo(1);
        assertThat(view.steps()).extracting(ExchangeView.Step::service)
                .containsExactly(ObservedService.STORAGE, ObservedService.STRIPE);
        ExchangeView.Step storage = view.steps().get(0);
        assertThat(storage.calls()).isEqualTo(3);
        assertThat(storage.failures()).isEqualTo(1);
        assertThat(storage.durationMs()).isEqualTo(17);
        assertThat(storage.code()).isEqualTo("503");
        assertThat(storage.deferred()).isFalse();
    }

    @Test
    @DisplayName("ne rend que ce qui a changé ; un échec tardif fait passer une lecture avec les actions")
    void onlyChanges() {
        Exchange read = done("GET", "/trips", 200);
        long revision = log.revision();
        assertThat(log.changedSince(revision, true)).isEmpty();

        log.step(read, ObservedService.EMAIL, 5, "429", 90 * MS);
        assertThat(log.changedSince(revision, false)).singleElement()
                .satisfies(v -> assertThat(v.result()).isEqualTo(Result.INCOMPLETE));
        assertThat(log.changedSince(0, true)).hasSize(1);
        log.step(read, ObservedService.EMAIL, 5, "429", 95 * MS);
        assertThat(log.changedSince(0, true)).hasSize(1);
    }

    @Test
    @DisplayName("origine : l'action la dit, sauf un navigateur ou un auteur précisé par le code")
    void origins() {
        Exchange provider = exchange(ExchangeOrigin.OTHER);
        log.finish(provider, "POST", "/payments/webhook", 200, 5);
        Exchange web = exchange(ExchangeOrigin.WEB);
        log.finish(web, "POST", "/announcements", 201, 5);
        Exchange message = exchange(ExchangeOrigin.OTHER);
        log.actor(message, ExchangeOrigin.TRAVELER_APP);
        log.finish(message, "POST", "/internal/messaging/notify", 200, 5);

        assertThat(log.changedSince(0, false)).extracting(ExchangeView::origin)
                .containsExactly(ExchangeOrigin.TRAVELER_APP, ExchangeOrigin.WEB, ExchangeOrigin.STRIPE);
    }

    @Test
    @DisplayName("à écrire : une fois posé, et de nouveau s'il change pendant l'écriture")
    void unsaved() {
        done("POST", "/announcements", 201);
        assertThat(log.unsaved(Long.MAX_VALUE, 0, 10)).as("historique éteint").isEmpty();
        log.record(true);
        Exchange e = done("POST", "/announcements", 201);
        done("GET", "/bids/me", 200);
        assertThat(log.unsaved(System.nanoTime(), 60_000 * MS, 10)).isEmpty();

        List<ExchangeLog.Unsaved> batch = log.unsaved(System.nanoTime(), 0, 10);
        assertThat(batch).extracting(ExchangeLog.Unsaved::action).containsExactly(true, false);
        log.step(e, ObservedService.NOTIFICATIONS, 1, null, System.nanoTime());
        log.saved(batch);
        assertThat(log.unsaved(System.nanoTime(), 0, 10)).singleElement()
                .satisfies(u -> assertThat(u.view().steps()).hasSize(1));

        for (int i = 0; i < ExchangeLog.MAX_UNSAVED + 10; i++) {
            done("GET", "/bids/me", 200);
        }
        assertThat(log.unsaved(System.nanoTime(), 0, Integer.MAX_VALUE)).hasSize(ExchangeLog.MAX_UNSAVED);
        log.record(false);
        assertThat(log.unsaved(System.nanoTime(), 0, 10)).isEmpty();
    }
}
