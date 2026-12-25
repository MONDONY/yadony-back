package com.yadony.api.supervision;

import com.yadony.api.common.supervision.ExchangeTrace;
import com.yadony.api.common.supervision.ObservedService;
import com.yadony.api.common.supervision.ServiceCalls;
import com.yadony.api.common.supervision.ServiceHealth;
import com.yadony.api.common.supervision.ServiceProbe;
import com.yadony.api.supervision.dto.ExchangesResponse;
import com.yadony.api.supervision.dto.SupervisionResponse;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Assemble l'état des services. Les vérifications partent en arrière-plan, au plus une par
 * service toutes les {@link #PROBE_INTERVAL}, et seulement quand la page est consultée : un
 * prestataire muet ne ralentit pas la réponse, et rien n'est appelé quand personne ne regarde.
 */
@Service
public class SupervisionService {

    static final Duration PROBE_INTERVAL = Duration.ofSeconds(30);
    static final Duration PROBE_TIMEOUT = Duration.ofSeconds(12);
    /** Emprunts de connexion tenus par Hikari : l'activité réelle de la base. */
    static final String DB_TIMER = "hikaricp.connections.usage";

    private static final class Run {
        final Instant startedAt;
        volatile boolean finished;
        volatile boolean reported;

        Run(Instant startedAt) {
            this.startedAt = startedAt;
        }
    }

    private final List<ServiceProbe> probes;
    private final MeterRegistry meters;
    private final Clock clock;
    private final boolean probesEnabled;
    private final ExecutorService executor;
    private final Instant startedAt;
    private final Map<ObservedService, Run> runs = new ConcurrentHashMap<>();

    @Autowired
    public SupervisionService(List<ServiceProbe> probes, MeterRegistry meters,
                              @Value("${yadony.supervision.probes-enabled:true}") boolean probesEnabled) {
        this(probes, meters, Clock.systemUTC(), probesEnabled, Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "supervision-probe");
            t.setDaemon(true);
            return t;
        }));
    }

    SupervisionService(List<ServiceProbe> probes, MeterRegistry meters, Clock clock, boolean probesEnabled,
                       ExecutorService executor) {
        this.probes = probes;
        this.meters = meters;
        this.clock = clock;
        this.probesEnabled = probesEnabled;
        this.executor = executor;
        this.startedAt = clock.instant();
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    public SupervisionResponse snapshot() {
        Instant now = clock.instant();
        if (probesEnabled) {
            probes.stream().filter(ServiceProbe::enabled).forEach(p -> refresh(p, now));
        }
        boolean checking = runs.values().stream().anyMatch(r -> !r.finished && !r.reported);
        List<ServiceHealth> services = Arrays.stream(ObservedService.values()).map(this::health).toList();
        return new SupervisionResponse(now, startedAt, checking, services, ServiceCalls.recentErrors());
    }

    public ExchangesResponse exchanges(long after, boolean everything) {
        // Révision lue AVANT la liste : un échange arrivé entre les deux sera relu, jamais perdu.
        long revision = ExchangeTrace.revision();
        return new ExchangesResponse(startedAt, revision, ExchangeTrace.changedSince(after, everything));
    }

    private synchronized void refresh(ServiceProbe probe, Instant now) {
        Run last = runs.get(probe.service());
        if (last != null && !last.finished) {
            Duration running = Duration.between(last.startedAt, now);
            if (running.compareTo(PROBE_TIMEOUT) >= 0 && !last.reported) {
                last.reported = true;
                ServiceCalls.probeTimedOut(probe.service(), running.toMillis());
            }
            return; // une seule vérification à la fois : un service muet n'empile pas les threads
        }
        if (last != null && Duration.between(last.startedAt, now).compareTo(PROBE_INTERVAL) < 0) {
            return;
        }
        Run run = new Run(now);
        runs.put(probe.service(), run);
        executor.execute(() -> {
            try {
                ServiceCalls.runProbe(probe);
            } finally {
                run.finished = true;
            }
        });
    }

    private ServiceHealth health(ObservedService service) {
        ServiceHealth h = ServiceCalls.health(service);
        boolean disabled = probes.stream().anyMatch(p -> p.service() == service && !p.enabled());
        if (disabled) {
            return new ServiceHealth(service, ServiceHealth.State.DISABLED, h.totalCalls(), h.recentCalls(),
                    h.recentFailures(), h.averageMs(), h.lastCallAt(), h.lastFailureAt(), h.lastFailureCode());
        }
        if (service == ObservedService.DATABASE) {
            Timer timer = meters.find(DB_TIMER).timer();
            long total = timer == null ? h.totalCalls() : timer.count();
            return new ServiceHealth(service, h.state(), total, h.recentCalls(), h.recentFailures(),
                    h.averageMs(), h.lastCallAt(), h.lastFailureAt(), h.lastFailureCode());
        }
        return h;
    }
}
