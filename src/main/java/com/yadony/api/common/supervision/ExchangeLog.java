package com.yadony.api.common.supervision;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/**
 * Derniers échanges, en mémoire. Deux files séparées : les lectures d'écran, vingt fois plus
 * nombreuses, ne chassent jamais les actions ni les échecs.
 */
public class ExchangeLog {

    static final int MAX_ACTIONS = 500;
    static final int MAX_OTHERS = 200;
    static final int MAX_READ = 100;
    /** Échanges en attente d'écriture : au-delà (base coupée longtemps), les plus anciens sont perdus. */
    static final int MAX_UNSAVED = 5_000;

    /**
     * Échange prêt à être écrit dans l'historique.
     *
     * @param revision version lue : si l'échange a changé depuis, il reste à réécrire
     */
    public record Unsaved(ExchangeView view, boolean action, long revision) {
    }

    /** Échange en cours. Modifié par le fil de la requête puis par ses suites différées. */
    static final class Exchange {
        private final String requestId;
        private final Instant at;
        private final long startNanos;
        private final ExchangeOrigin caller;
        private final AtomicInteger sql = new AtomicInteger();
        private final Map<ObservedService, ExchangeView.Step> steps = new EnumMap<>(ObservedService.class);
        private ExchangeOrigin actor;
        private long id;
        private long revision;
        private long changedNanos;
        private ExchangeKind kind;
        private String method;
        private String route;
        private int httpStatus;
        private long durationMs;
        private boolean stored;
        private boolean action;

        Exchange(String requestId, ExchangeOrigin caller, Instant at, long startNanos) {
            this.requestId = requestId;
            this.caller = caller;
            this.at = at;
            this.startNanos = startNanos;
        }

        void countSql() {
            sql.incrementAndGet();
        }
    }

    private final Deque<Exchange> actions = new ArrayDeque<>();
    private final Deque<Exchange> others = new ArrayDeque<>();
    private final Map<Long, Exchange> unsaved = new LinkedHashMap<>();
    private boolean recording;
    private long revision;
    private long nextId = 1;

    synchronized void actor(Exchange e, ExchangeOrigin actor) {
        e.actor = actor;
    }

    synchronized void step(Exchange e, ObservedService service, long durationMs, String failureCode, long nowNanos) {
        long start = Math.max(0, (nowNanos - e.startNanos) / 1_000_000 - durationMs);
        ExchangeView.Step before = e.steps.get(service);
        int failed = failureCode == null ? 0 : 1;
        e.steps.put(service, before == null
                ? new ExchangeView.Step(service, start, durationMs, 1, failed, failureCode, e.stored)
                : new ExchangeView.Step(service, before.startMs(), before.durationMs() + durationMs,
                        before.calls() + 1, before.failures() + failed,
                        failureCode == null ? before.code() : failureCode, before.deferred()));
        if (!e.stored) {
            return;
        }
        e.revision = ++revision;
        toSave(e, nowNanos);
        // Une suite différée a échoué : l'échange passe avec les actions, où il sera vu et gardé.
        if (failed == 1 && !e.action && others.remove(e)) {
            keep(e, true);
        }
    }

    synchronized void finish(Exchange e, String method, String route, int httpStatus, long durationMs) {
        e.method = method;
        e.route = route;
        e.httpStatus = httpStatus;
        e.durationMs = durationMs;
        e.kind = ExchangeKind.of(method, route);
        e.id = nextId++;
        e.revision = ++revision;
        e.stored = true;
        keep(e, e.kind != null || broken(e));
        toSave(e, System.nanoTime());
    }

    /** L'historique est branché : sans lui, rien n'est mis de côté pour être écrit. */
    synchronized void record(boolean on) {
        recording = on;
        if (!on) {
            unsaved.clear();
        }
    }

    private void toSave(Exchange e, long nowNanos) {
        if (!recording) {
            return;
        }
        e.changedNanos = nowNanos;
        unsaved.put(e.id, e);
        if (unsaved.size() > MAX_UNSAVED) {
            unsaved.remove(unsaved.keySet().iterator().next());
        }
    }

    /**
     * Échanges à écrire, du plus ancien au plus récent. Ceux qui ont bougé il y a moins de
     * {@code settleNanos} attendent : leur notification part souvent juste après la réponse.
     */
    synchronized List<Unsaved> unsaved(long nowNanos, long settleNanos, int max) {
        return unsaved.values().stream()
                .filter(e -> nowNanos - e.changedNanos >= settleNanos)
                .limit(max)
                .map(e -> new Unsaved(view(e), e.action, e.revision))
                .toList();
    }

    /** Écrits : ceux qui ont changé entre-temps restent à réécrire. */
    synchronized void saved(List<Unsaved> written) {
        for (Unsaved w : written) {
            Exchange e = unsaved.get(w.view().id());
            if (e != null && e.revision == w.revision()) {
                unsaved.remove(w.view().id());
            }
        }
    }

    private void keep(Exchange e, boolean action) {
        e.action = action;
        Deque<Exchange> queue = action ? actions : others;
        queue.addFirst(e);
        while (queue.size() > (action ? MAX_ACTIONS : MAX_OTHERS)) {
            queue.removeLast();
        }
    }

    /** Révision courante : à renvoyer au prochain appel pour ne lire que les nouveautés. */
    public synchronized long revision() {
        return revision;
    }

    /** Échanges ajoutés ou modifiés après {@code after}, du plus récent au plus ancien. */
    public synchronized List<ExchangeView> changedSince(long after, boolean everything) {
        Stream<Exchange> all = everything ? Stream.concat(actions.stream(), others.stream()) : actions.stream();
        return all.filter(e -> e.revision > after)
                .sorted(Comparator.comparingLong((Exchange e) -> e.id).reversed())
                .limit(MAX_READ)
                .map(ExchangeLog::view)
                .toList();
    }

    private static boolean broken(Exchange e) {
        return e.httpStatus >= 500 || e.steps.values().stream().anyMatch(s -> s.failures() > 0);
    }

    private static ExchangeView view(Exchange e) {
        ExchangeView.Result result = e.httpStatus >= 500 ? ExchangeView.Result.FAILED
                : broken(e) ? ExchangeView.Result.INCOMPLETE
                : e.httpStatus >= 400 ? ExchangeView.Result.REFUSED
                : ExchangeView.Result.DONE;
        List<ExchangeView.Step> steps = e.steps.values().stream()
                .sorted(Comparator.comparingLong(ExchangeView.Step::startMs)).toList();
        return new ExchangeView(e.id, e.requestId, e.at, e.kind, origin(e), e.method, e.route, e.httpStatus,
                e.durationMs, result, e.sql.get(), steps);
    }

    private static ExchangeOrigin origin(Exchange e) {
        if (e.actor != null) {
            return e.actor;
        }
        // Un message arrive par la fonction Firebase et une réponse par un robot : l'action dit d'où.
        boolean known = e.caller == ExchangeOrigin.WEB;
        return e.kind == null || known ? e.caller : e.kind.origin();
    }
}
