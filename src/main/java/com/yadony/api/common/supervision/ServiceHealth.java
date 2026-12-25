package com.yadony.api.common.supervision;

import java.time.Instant;

/** Photo de l'état d'un service, calculée à partir des derniers appels observés. */
public record ServiceHealth(ObservedService service, State state, long totalCalls, long recentCalls,
                            long recentFailures, Long averageMs, Instant lastCallAt,
                            Instant lastFailureAt, String lastFailureCode) {

    public enum State {
        /** Répond normalement. */
        UP,
        /** Répond, mais lentement. */
        SLOW,
        /** Répond, avec au moins un échec récent. */
        UNSTABLE,
        /** Les derniers appels ont tous échoué. */
        DOWN,
        /** Aucun appel récent : on ne sait pas. */
        UNKNOWN,
        /** Non configuré sur cet environnement. */
        DISABLED
    }
}
