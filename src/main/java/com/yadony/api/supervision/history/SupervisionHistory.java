package com.yadony.api.supervision.history;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.supervision.ExchangeLog;
import com.yadony.api.common.supervision.ExchangeTrace;
import com.yadony.api.common.supervision.ExchangeView;
import com.yadony.api.common.supervision.ObservedService;
import com.yadony.api.common.supervision.ServiceCallLog;
import com.yadony.api.common.supervision.ServiceCalls;
import com.yadony.api.supervision.dto.HistoryResponse;
import com.yadony.api.supervision.dto.UsageResponse;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Historique de la page « En direct » : comptages par minute et échanges, écrits en arrière-plan.
 *
 * <p>Tout se passe dans un fil à part, préparation des tables comprise : une base lente, un espace
 * impossible à créer ou une écriture refusée font un trou dans l'historique, jamais un démarrage
 * raté ni une requête ralentie.
 */
@Service
public class SupervisionHistory {

    static final Duration KEEP_ACTIONS = Duration.ofDays(30);
    static final Duration KEEP_READINGS = Duration.ofDays(7);
    static final Duration MAX_PERIOD = Duration.ofDays(31);
    static final int PAGE = 500;
    static final int MAX_BUCKETS = 48;

    private static final Logger log = LoggerFactory.getLogger(SupervisionHistory.class);
    private static final Duration FLUSH = Duration.ofSeconds(5);
    /** Le temps que la notification d'un échange parte et le rejoigne. */
    private static final Duration SETTLE = Duration.ofSeconds(10);
    private static final Duration RETRY_SETUP = Duration.ofMinutes(10);
    private static final Duration PURGE_EVERY = Duration.ofHours(6);
    private static final int BATCH = 500;
    private static final long[] BUCKET_SECONDS =
            {60, 300, 900, 1_800, 3_600, 7_200, 10_800, 21_600, 43_200, 86_400};

    private final HistoryStore store;
    private final Clock clock;
    private final boolean enabled;
    private final UUID bootId = UUID.randomUUID();
    private ScheduledExecutorService executor;
    private volatile boolean ready;
    private Instant nextSetup = Instant.MIN;
    private Instant nextPurge = Instant.MIN;
    private boolean failing;

    @Autowired
    public SupervisionHistory(DataSource dataSource, ObjectMapper json,
                              @Value("${yadony.supervision.history-enabled:true}") boolean enabled) {
        this(new HistoryStore(dataSource, json), Clock.systemUTC(), enabled);
    }

    SupervisionHistory(HistoryStore store, Clock clock, boolean enabled) {
        this.store = store;
        this.clock = clock;
        this.enabled = enabled;
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void start() {
        if (!enabled || executor != null) {
            return;
        }
        ExchangeTrace.record(true);
        ServiceCalls.record(true);
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "supervision-history");
            t.setDaemon(true);
            return t;
        });
        executor.scheduleWithFixedDelay(() -> flush(SETTLE), 0, FLUSH.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Écrit ce qui attend avant l'arrêt, dans la limite de quelques secondes. */
    @PreDestroy
    synchronized void stop() {
        if (executor == null) {
            return;
        }
        executor.submit(() -> flush(Duration.ZERO));
        executor.shutdown();
        try {
            if (!executor.awaitTermination(3, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        ExchangeTrace.record(false);
        ServiceCalls.record(false);
        executor = null;
    }

    /** N'échoue jamais : une exception arrêterait la répétition pour de bon. */
    void flush(Duration settle) {
        try {
            Instant now = clock.instant();
            if (!ready) {
                if (now.isBefore(nextSetup)) {
                    return;
                }
                nextSetup = now.plus(RETRY_SETUP);
                store.migrate();
                ready = true;
            }
            saveCounts();
            saveExchanges(settle);
            if (!now.isBefore(nextPurge)) {
                store.purge(now.minus(KEEP_ACTIONS), now.minus(KEEP_READINGS));
                nextPurge = now.plus(PURGE_EVERY);
            }
            failing = false;
        } catch (RuntimeException | LinkageError e) {
            // Une ligne par panne, pas une toutes les cinq secondes.
            if (!failing) {
                log.warn("Historique de supervision non écrit : {}", e.toString());
            }
            failing = true;
        }
    }

    private void saveCounts() {
        List<ServiceCallLog.MinuteCount> counts = ServiceCalls.takeCounts();
        if (counts.isEmpty()) {
            return;
        }
        try {
            store.addCounts(counts);
        } catch (RuntimeException e) {
            ServiceCalls.giveBack(counts);
            throw e;
        }
    }

    private void saveExchanges(Duration settle) {
        List<ExchangeLog.Unsaved> batch;
        do {
            batch = ExchangeTrace.unsaved(settle, BATCH);
            if (!batch.isEmpty()) {
                store.saveExchanges(bootId, batch);
                ExchangeTrace.saved(batch);
            }
        } while (batch.size() == BATCH);
    }

    public UsageResponse usage(Instant from, Instant to) {
        check(from, to);
        Instant start = from.truncatedTo(ChronoUnit.MINUTES);
        if (!ready) {
            return new UsageResponse(false, null, start, to, 0, List.of());
        }
        long seconds = Math.max(60, Duration.between(start, to).toSeconds());
        long bucket = Arrays.stream(BUCKET_SECONDS).filter(b -> seconds <= b * MAX_BUCKETS).findFirst()
                .orElse(BUCKET_SECONDS[BUCKET_SECONDS.length - 1]);
        int count = (int) Math.ceilDiv(seconds, bucket);
        Map<ObservedService, long[]> series = new EnumMap<>(ObservedService.class);
        Map<ObservedService, long[]> totals = new EnumMap<>(ObservedService.class);
        for (HistoryStore.Usage u : store.usage(start, to, bucket)) {
            series.computeIfAbsent(u.service(), s -> new long[count])[Math.min(count - 1, u.bucket())] += u.calls();
            long[] total = totals.computeIfAbsent(u.service(), s -> new long[3]);
            total[0] += u.calls();
            total[1] += u.failures();
            total[2] += u.totalMs();
        }
        List<UsageResponse.ServiceUsage> services = totals.entrySet().stream()
                .map(e -> new UsageResponse.ServiceUsage(e.getKey(), e.getValue()[0], e.getValue()[1],
                        average(e.getKey(), e.getValue()), Arrays.stream(series.get(e.getKey())).boxed().toList()))
                .sorted((a, b) -> Long.compare(b.calls(), a.calls()))
                .toList();
        return new UsageResponse(true, store.since(), start, to, bucket, services);
    }

    /** La base est comptée en requêtes, sans durée : une moyenne à zéro serait fausse. */
    private static Long average(ObservedService service, long[] total) {
        return service == ObservedService.DATABASE || total[0] == 0 ? null
                : Math.round((double) total[2] / total[0]);
    }

    public HistoryResponse exchanges(Instant from, Instant to, ObservedService service, boolean everything,
                                     boolean failed, boolean oldestFirst, String cursor) {
        check(from, to);
        if (!ready) {
            return new HistoryResponse(false, List.of(), null);
        }
        // Tout échange passe par le serveur : le filtrer reviendrait à ne rien filtrer.
        ObservedService filter = service == ObservedService.SERVER ? null : service;
        List<ExchangeView> found = store.exchanges(new HistoryStore.Filter(from, to, filter, everything, failed),
                parse(cursor), oldestFirst, PAGE + 1);
        if (found.size() <= PAGE) {
            return new HistoryResponse(true, found, null);
        }
        List<ExchangeView> page = found.subList(0, PAGE);
        ExchangeView last = page.get(PAGE - 1);
        return new HistoryResponse(true, List.copyOf(page), last.at() + "_" + last.id());
    }

    private static HistoryStore.Cursor parse(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        int split = cursor.lastIndexOf('_');
        try {
            return new HistoryStore.Cursor(Instant.parse(cursor.substring(0, split)),
                    Long.parseLong(cursor.substring(split + 1)));
        } catch (RuntimeException e) {
            throw invalidPeriod();
        }
    }

    private static void check(Instant from, Instant to) {
        if (!from.isBefore(to) || Duration.between(from, to).compareTo(MAX_PERIOD) > 0) {
            throw invalidPeriod();
        }
    }

    private static YadonyBusinessException invalidPeriod() {
        return YadonyBusinessException.localized(HttpStatus.BAD_REQUEST, "supervision-invalid-period",
                "problem.admin.supervision-invalid-period");
    }
}
