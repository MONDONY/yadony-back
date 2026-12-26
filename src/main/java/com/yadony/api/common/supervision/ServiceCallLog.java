package com.yadony.api.common.supervision;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Mémoire des appels aux services : compteurs par minute sur {@link #WINDOW} et dernières
 * erreurs. En mémoire seulement (une seule instance du back) : remise à zéro au redémarrage.
 *
 * <p>Une vérification ({@code probe}) compte pour l'état mais pas dans les volumes affichés,
 * qui ne montrent que l'activité réelle.
 */
public class ServiceCallLog {

    static final Duration WINDOW = Duration.ofMinutes(15);
    /** Un échec colore le service pendant cette durée après son retour à la normale. */
    static final Duration UNSTABLE_WINDOW = Duration.ofMinutes(5);
    static final int MAX_ERRORS = 100;
    /** Le serveur reçoit beaucoup d'appels : une erreur isolée ne le dit pas instable. */
    static final int SERVER_MIN_FAILURES = 5;
    static final double SERVER_FAILURE_RATE = 0.05;

    /** Un mois de minutes pour un service : largement assez pour une base coupée quelques heures. */
    static final int MAX_UNSAVED = 45_000;

    /** Comptage d'un service sur une minute, à ajouter à l'historique. */
    public record MinuteCount(ObservedService service, Instant minute, long calls, long failures, long totalMs) {

        MinuteCount plus(MinuteCount other) {
            return new MinuteCount(service, minute, calls + other.calls, failures + other.failures,
                    totalMs + other.totalMs);
        }
    }

    private record MinuteKey(ObservedService service, Instant minute) {
    }

    private static final int CONSECUTIVE_FAILURES_DOWN = 2;
    private static final Pattern UNSAFE_CODE = Pattern.compile("[^A-Za-z0-9_.-]");
    private static final int CODE_MAX = 60;

    private static final class Minute {
        final long index;
        long calls;
        long failures;
        long totalMs;
        long observed;
        long observedFailures;

        Minute(long index) {
            this.index = index;
        }
    }

    private static final class Activity {
        final Deque<Minute> minutes = new ArrayDeque<>();
        long total;
        int consecutiveFailures;
        long lastMs;
        Instant lastCallAt;
        Instant lastFailureAt;
        String lastFailureCode;
    }

    private final Map<ObservedService, Activity> activities = new EnumMap<>(ObservedService.class);
    private final Deque<ServiceError> errors = new ArrayDeque<>();
    private final Map<MinuteKey, MinuteCount> unsaved = new HashMap<>();
    private boolean recording;
    private long nextErrorId = 1;

    public synchronized void success(ObservedService service, long durationMs, boolean probe, Instant now) {
        Activity a = observe(service, durationMs, probe, now);
        a.consecutiveFailures = 0;
    }

    public synchronized void failure(ObservedService service, long durationMs, boolean probe, String code,
                                     String requestId, Instant now) {
        Activity a = observe(service, durationMs, probe, now);
        Minute minute = a.minutes.peekLast();
        minute.observedFailures++;
        if (!probe) {
            minute.failures++;
            count(service, now, 0, 1, 0);
        }
        a.consecutiveFailures++;
        a.lastFailureAt = now;
        a.lastFailureCode = clean(code);
        // Une panne longue ne doit pas remplir la liste d'une ligne par vérification.
        if (!probe || a.consecutiveFailures == 1) {
            add(new ServiceError(nextErrorId++, now, service, a.lastFailureCode, requestId, null, null, null));
        }
    }

    /**
     * Réponse 5xx rendue par le serveur. Quand la même requête a déjà signalé la panne d'un
     * service, la ligne existante est complétée : une panne, une seule ligne.
     */
    public synchronized void serverError(long durationMs, String code, String requestId, String method,
                                         String route, int httpStatus, Instant now) {
        Activity a = observe(ObservedService.SERVER, durationMs, false, now);
        Minute minute = a.minutes.peekLast();
        minute.failures++;
        count(ObservedService.SERVER, now, 0, 1, 0);
        minute.observedFailures++;
        a.consecutiveFailures++;
        a.lastFailureAt = now;
        a.lastFailureCode = clean(code);
        if (requestId != null) {
            List<ServiceError> copy = new ArrayList<>(errors);
            for (int i = 0; i < copy.size(); i++) {
                ServiceError e = copy.get(i);
                if (requestId.equals(e.requestId()) && e.httpStatus() == null) {
                    copy.set(i, e.withRequest(method, route, httpStatus));
                    errors.clear();
                    errors.addAll(copy);
                    return;
                }
            }
        }
        add(new ServiceError(nextErrorId++, now, ObservedService.SERVER, a.lastFailureCode, requestId,
                method, route, httpStatus));
    }

    synchronized void record(boolean on) {
        recording = on;
        if (!on) {
            unsaved.clear();
        }
    }

    synchronized void count(ObservedService service, Instant at, long calls, long failures, long totalMs) {
        if (recording) {
            add(new MinuteCount(service, at.truncatedTo(ChronoUnit.MINUTES), calls, failures, totalMs));
        }
    }

    private void add(MinuteCount count) {
        MinuteKey key = new MinuteKey(count.service(), count.minute());
        if (unsaved.containsKey(key) || unsaved.size() < MAX_UNSAVED) {
            unsaved.merge(key, count, MinuteCount::plus);
        }
    }

    /** Comptages à écrire. Retirés : les rendre par {@link #giveBack} si l'écriture échoue. */
    synchronized List<MinuteCount> takeCounts() {
        List<MinuteCount> counts = List.copyOf(unsaved.values());
        unsaved.clear();
        return counts;
    }

    synchronized void giveBack(List<MinuteCount> counts) {
        counts.forEach(this::add);
    }

    /** Dernières erreurs, la plus récente d'abord. */
    public synchronized List<ServiceError> recentErrors() {
        return List.copyOf(errors);
    }

    public synchronized ServiceHealth health(ObservedService service, Instant now) {
        Activity a = activities.get(service);
        if (a == null) {
            return new ServiceHealth(service, ServiceHealth.State.UNKNOWN, 0, 0, 0, null, null, null, null);
        }
        prune(a, now);
        long calls = 0;
        long failures = 0;
        long totalMs = 0;
        long observedRecently = 0;
        long failuresRecently = 0;
        long unstableFrom = minuteOf(now.minus(UNSTABLE_WINDOW));
        for (Minute m : a.minutes) {
            calls += m.calls;
            failures += m.failures;
            totalMs += m.totalMs;
            if (m.index > unstableFrom) {
                observedRecently += m.observed;
                failuresRecently += m.observedFailures;
            }
        }
        long averageMs = calls > 0 ? Math.round((double) totalMs / calls) : a.lastMs;
        ServiceHealth.State state;
        if (a.minutes.isEmpty()) {
            state = ServiceHealth.State.UNKNOWN;
        } else if (service == ObservedService.SERVER) {
            boolean unstable = failuresRecently >= SERVER_MIN_FAILURES
                    && failuresRecently >= observedRecently * SERVER_FAILURE_RATE;
            state = unstable ? ServiceHealth.State.UNSTABLE : upOrSlow(service, averageMs);
        } else if (a.consecutiveFailures >= CONSECUTIVE_FAILURES_DOWN) {
            state = ServiceHealth.State.DOWN;
        } else if (failuresRecently > 0) {
            state = ServiceHealth.State.UNSTABLE;
        } else {
            state = upOrSlow(service, averageMs);
        }
        return new ServiceHealth(service, state, a.total, calls, failures,
                a.minutes.isEmpty() ? null : averageMs, a.lastCallAt, a.lastFailureAt, a.lastFailureCode);
    }

    private static ServiceHealth.State upOrSlow(ObservedService service, long averageMs) {
        return averageMs >= service.slowMs() ? ServiceHealth.State.SLOW : ServiceHealth.State.UP;
    }

    private Activity observe(ObservedService service, long durationMs, boolean probe, Instant now) {
        Activity a = activities.computeIfAbsent(service, s -> new Activity());
        prune(a, now);
        long index = minuteOf(now);
        Minute minute = a.minutes.peekLast();
        if (minute == null || minute.index != index) {
            minute = new Minute(index);
            a.minutes.addLast(minute);
        }
        long ms = Math.max(0, durationMs);
        minute.observed++;
        if (!probe) {
            minute.calls++;
            minute.totalMs += ms;
            a.total++;
            count(service, now, 1, 0, ms);
        }
        a.lastMs = ms;
        a.lastCallAt = now;
        return a;
    }

    private static void prune(Activity a, Instant now) {
        long oldest = minuteOf(now.minus(WINDOW));
        while (!a.minutes.isEmpty() && a.minutes.peekFirst().index <= oldest) {
            a.minutes.removeFirst();
        }
    }

    private void add(ServiceError error) {
        errors.addFirst(error);
        while (errors.size() > MAX_ERRORS) {
            errors.removeLast();
        }
    }

    private static long minuteOf(Instant at) {
        return Math.floorDiv(at.getEpochSecond(), 60);
    }

    static String clean(String code) {
        if (code == null || code.isBlank()) {
            return "UNKNOWN";
        }
        String safe = UNSAFE_CODE.matcher(code).replaceAll("_");
        return safe.length() > CODE_MAX ? safe.substring(0, CODE_MAX) : safe;
    }
}
