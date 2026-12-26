package com.yadony.api.common.supervision;

import com.yadony.api.common.RequestCorrelationFilter;
import org.slf4j.MDC;

import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.LongAdder;

/**
 * Point d'entrée statique du suivi des services : les clients HTTP sortants sont construits à
 * la main dans plusieurs packages (sans injection), un appel statique évite de changer leurs
 * constructeurs. Observer un appel ne doit jamais le faire échouer.
 */
public final class ServiceCalls {

    public static final String TIMEOUT = "TIMEOUT";
    public static final String UNREACHABLE = "UNREACHABLE";

    private static final class Probe {
        final ObservedService service;
        boolean observed;

        Probe(ObservedService service) {
            this.service = service;
        }
    }

    private static final ThreadLocal<Probe> PROBE = new ThreadLocal<>();
    private static volatile ServiceCallLog callLog = new ServiceCallLog();

    private ServiceCalls() {
    }

    public static void success(ObservedService service, long durationMs) {
        boolean probe = probing(service);
        callLog.success(service, durationMs, probe, Instant.now());
        if (!probe) {
            ExchangeTrace.step(service, durationMs, null);
        }
    }

    public static void failure(ObservedService service, long durationMs, String code) {
        boolean probe = probing(service);
        callLog.failure(service, durationMs, probe, code,
                MDC.get(RequestCorrelationFilter.MDC_KEY), Instant.now());
        if (!probe) {
            ExchangeTrace.step(service, durationMs, ServiceCallLog.clean(code));
        }
    }

    /** Classe une réponse HTTP selon les statuts d'échec du service. */
    public static void response(ObservedService service, long durationMs, int httpStatus) {
        if (service.isFailure(httpStatus)) {
            failure(service, durationMs, String.valueOf(httpStatus));
        } else {
            success(service, durationMs);
        }
    }

    public static void serverError(long durationMs, String code, String requestId, String method,
                                   String route, int httpStatus) {
        callLog.serverError(durationMs, code, requestId, method, route, httpStatus, Instant.now());
    }

    /** {@link #TIMEOUT} si l'appel a expiré, {@link #UNREACHABLE} sinon. */
    public static String networkCode(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof SocketTimeoutException || t instanceof HttpTimeoutException
                    || t instanceof TimeoutException) {
                return TIMEOUT;
            }
        }
        return UNREACHABLE;
    }

    /**
     * Lance une vérification : les appels observés pendant son exécution ne comptent pas comme
     * activité réelle. Si le client du service n'a rien signalé lui-même (base, Firestore,
     * notifications), le résultat de la vérification fait foi.
     */
    public static void runProbe(ServiceProbe probe) {
        Probe current = new Probe(probe.service());
        PROBE.set(current);
        long start = System.nanoTime();
        try {
            probe.check();
            if (!current.observed) {
                success(probe.service(), elapsedMs(start));
            }
        } catch (Exception e) {
            if (!current.observed) {
                failure(probe.service(), elapsedMs(start), networkCode(e));
            }
        } finally {
            PROBE.remove();
        }
    }

    /** Une vérification qui ne rend pas la main : signalée depuis un autre thread. */
    public static void probeTimedOut(ObservedService service, long durationMs) {
        callLog.failure(service, durationMs, true, TIMEOUT, null, Instant.now());
    }

    private static final LongAdder SQL = new LongAdder();

    /** La base n'a pas de client à observer : son activité est le nombre de requêtes SQL. */
    static void countSql() {
        SQL.increment();
    }

    public static void record(boolean on) {
        callLog.record(on);
    }

    /** Comptages par minute à ajouter à l'historique ; les rendre par {@link #giveBack} en cas d'échec. */
    public static List<ServiceCallLog.MinuteCount> takeCounts() {
        long sql = SQL.sumThenReset();
        if (sql > 0) {
            callLog.count(ObservedService.DATABASE, Instant.now(), sql, 0, 0);
        }
        return callLog.takeCounts();
    }

    public static void giveBack(List<ServiceCallLog.MinuteCount> counts) {
        callLog.giveBack(counts);
    }

    public static ServiceHealth health(ObservedService service) {
        return callLog.health(service, Instant.now());
    }

    public static List<ServiceError> recentErrors() {
        return callLog.recentErrors();
    }

    public static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    /** Repart d'une mémoire vide (tests). */
    public static void reset() {
        callLog = new ServiceCallLog();
    }

    private static boolean probing(ObservedService service) {
        Probe probe = PROBE.get();
        if (probe == null || probe.service != service) {
            return false;
        }
        probe.observed = true;
        return true;
    }
}
