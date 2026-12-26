package com.yadony.api.common.supervision;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * Échange porté par le fil courant. Point d'entrée statique, comme {@link ServiceCalls} : les
 * points d'observation sont répartis dans plusieurs packages. Hors requête (tâche planifiée,
 * démarrage), tous les appels sont sans effet.
 */
public final class ExchangeTrace {

    private static final ThreadLocal<ExchangeLog.Exchange> CURRENT = new ThreadLocal<>();
    private static volatile ExchangeLog exchangeLog = new ExchangeLog();

    private ExchangeTrace() {
    }

    public static void begin(String requestId, String userAgent) {
        CURRENT.set(new ExchangeLog.Exchange(requestId, caller(userAgent), Instant.now(), System.nanoTime()));
    }

    /** Range l'échange. Le fil est libéré par {@link #clear()}. */
    public static void finish(String method, String route, int httpStatus, long durationMs) {
        ExchangeLog.Exchange current = CURRENT.get();
        if (current != null) {
            exchangeLog.finish(current, method, route, httpStatus, durationMs);
        }
    }

    public static void clear() {
        CURRENT.remove();
    }

    /** Précise qui agit, quand le code le sait mieux que la route (auteur d'un message). */
    public static void actor(ExchangeOrigin actor) {
        ExchangeLog.Exchange current = CURRENT.get();
        if (current != null) {
            exchangeLog.actor(current, actor);
        }
    }

    static void step(ObservedService service, long durationMs, String failureCode) {
        ExchangeLog.Exchange current = CURRENT.get();
        // Le serveur et la fonction Firebase sont l'échange lui-même, pas une étape qu'il traverse.
        if (current != null && service != ObservedService.SERVER && service != ObservedService.MESSAGE_FUNCTION) {
            exchangeLog.step(current, service, durationMs, failureCode, System.nanoTime());
        }
    }

    static void countSql() {
        ExchangeLog.Exchange current = CURRENT.get();
        if (current != null) {
            current.countSql();
        }
    }

    /** La même tâche, rattachée à l'échange du fil qui la confie (traitements après la réponse). */
    public static Runnable carry(Runnable task) {
        ExchangeLog.Exchange current = CURRENT.get();
        if (current == null) {
            return task;
        }
        return () -> {
            ExchangeLog.Exchange before = CURRENT.get();
            CURRENT.set(current);
            try {
                task.run();
            } finally {
                if (before == null) {
                    CURRENT.remove();
                } else {
                    CURRENT.set(before);
                }
            }
        };
    }

    /** Met de côté les échanges à écrire dans l'historique. */
    public static void record(boolean on) {
        exchangeLog.record(on);
    }

    public static List<ExchangeLog.Unsaved> unsaved(Duration settle, int max) {
        return exchangeLog.unsaved(System.nanoTime(), settle.toNanos(), max);
    }

    public static void saved(List<ExchangeLog.Unsaved> written) {
        exchangeLog.saved(written);
    }

    public static long revision() {
        return exchangeLog.revision();
    }

    public static List<ExchangeView> changedSince(long after, boolean everything) {
        return exchangeLog.changedSince(after, everything);
    }

    /** Repart d'une mémoire vide (tests). */
    public static void reset() {
        CURRENT.remove();
        exchangeLog = new ExchangeLog();
    }

    /** Seule la famille du client est gardée, jamais le texte complet de l'en-tête. */
    static ExchangeOrigin caller(String userAgent) {
        String agent = userAgent == null ? "" : userAgent.toLowerCase(Locale.ROOT);
        if (agent.startsWith("dart")) {
            return ExchangeOrigin.APP;
        }
        return agent.startsWith("mozilla") ? ExchangeOrigin.WEB : ExchangeOrigin.OTHER;
    }
}
