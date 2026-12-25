package com.yadony.api.supervision;

import com.yadony.api.common.supervision.ObservedService;
import com.yadony.api.common.supervision.ServiceCalls;
import com.yadony.api.common.supervision.ServiceHealth;
import com.yadony.api.common.supervision.ServiceHealth.State;
import com.yadony.api.common.supervision.ServiceProbe;
import com.yadony.api.supervision.dto.SupervisionResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SupervisionServiceTest {

    /** Exécute à la demande : rend visible une vérification « en cours ». */
    private static final class ManualExecutor extends AbstractExecutorService {
        final List<Runnable> pending = new ArrayList<>();
        boolean stopped;

        void runAll() {
            List<Runnable> now = List.copyOf(pending);
            pending.clear();
            now.forEach(Runnable::run);
        }

        @Override public void execute(Runnable command) { pending.add(command); }
        @Override public void shutdown() { stopped = true; }
        @Override public List<Runnable> shutdownNow() { stopped = true; return List.of(); }
        @Override public boolean isShutdown() { return stopped; }
        @Override public boolean isTerminated() { return stopped; }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
    }

    private static final class FakeProbe implements ServiceProbe {
        final ObservedService service;
        final boolean enabled;
        int checks;

        FakeProbe(ObservedService service, boolean enabled) {
            this.service = service;
            this.enabled = enabled;
        }

        @Override public ObservedService service() { return service; }
        @Override public boolean enabled() { return enabled; }
        @Override public void check() { checks++; }
    }

    private final Instant start = Instant.now();
    private final Clock clock = mock(Clock.class);
    private final ManualExecutor executor = new ManualExecutor();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final FakeProbe stripe = new FakeProbe(ObservedService.STRIPE, true);
    private final FakeProbe mobileMoney = new FakeProbe(ObservedService.MOBILE_MONEY, false);

    @BeforeEach
    void setUp() {
        ServiceCalls.reset();
        at(Duration.ZERO);
    }

    @AfterEach
    void tearDown() {
        ServiceCalls.reset();
    }

    private void at(Duration sinceStart) {
        when(clock.instant()).thenReturn(start.plus(sinceStart));
    }

    private SupervisionService service(boolean probesEnabled) {
        return new SupervisionService(List.of(stripe, mobileMoney), meters, clock, probesEnabled, executor);
    }

    private static ServiceHealth of(SupervisionResponse response, ObservedService service) {
        return response.services().stream().filter(s -> s.service() == service).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("la première réponse n'attend pas les vérifications, la suivante en porte le résultat")
    void probesRunInBackground() {
        SupervisionService supervision = service(true);

        SupervisionResponse first = supervision.snapshot();
        assertThat(first.checking()).isTrue();
        assertThat(of(first, ObservedService.STRIPE).state()).isEqualTo(State.UNKNOWN);
        assertThat(first.services()).hasSize(ObservedService.values().length);

        executor.runAll();
        SupervisionResponse second = supervision.snapshot();
        assertThat(second.checking()).isFalse();
        assertThat(of(second, ObservedService.STRIPE).state()).isEqualTo(State.UP);
        assertThat(second.startedAt()).isEqualTo(start);
    }

    @Test
    @DisplayName("au plus une vérification par service et par intervalle")
    void throttlesProbes() {
        SupervisionService supervision = service(true);
        supervision.snapshot();
        executor.runAll();
        at(Duration.ofSeconds(10));
        supervision.snapshot();
        executor.runAll();
        assertThat(stripe.checks).isEqualTo(1);

        at(SupervisionService.PROBE_INTERVAL);
        supervision.snapshot();
        executor.runAll();
        assertThat(stripe.checks).isEqualTo(2);
    }

    @Test
    @DisplayName("prestataire muet : signalé une fois, sans empiler les vérifications")
    void reportsStuckProbe() {
        SupervisionService supervision = service(true);
        supervision.snapshot();
        at(Duration.ofSeconds(40));
        SupervisionResponse response = supervision.snapshot();
        supervision.snapshot();

        assertThat(executor.pending).hasSize(1);
        assertThat(response.checking()).isFalse();
        assertThat(of(response, ObservedService.STRIPE).lastFailureCode()).isEqualTo("TIMEOUT");
        assertThat(response.errors()).hasSize(1);
    }

    @Test
    void disabledServiceIsNotProbed() {
        SupervisionResponse response = service(true).snapshot();
        executor.runAll();
        assertThat(of(response, ObservedService.MOBILE_MONEY).state()).isEqualTo(State.DISABLED);
        assertThat(mobileMoney.checks).isZero();
    }

    @Test
    void probesCanBeTurnedOff() {
        SupervisionResponse response = service(false).snapshot();
        assertThat(executor.pending).isEmpty();
        assertThat(response.checking()).isFalse();
    }

    @Test
    void databaseActivityComesFromConnectionPool() {
        meters.timer(SupervisionService.DB_TIMER).record(Duration.ofMillis(3));
        meters.timer(SupervisionService.DB_TIMER).record(Duration.ofMillis(3));
        assertThat(of(service(false).snapshot(), ObservedService.DATABASE).totalCalls()).isEqualTo(2);
    }

    @Test
    void shutdownStopsExecutor() {
        service(true).shutdown();
        assertThat(executor.stopped).isTrue();
    }
}
