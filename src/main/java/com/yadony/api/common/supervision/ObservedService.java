package com.yadony.api.common.supervision;

import java.util.Set;

/**
 * Services montrés sur la page « En direct » de la console.
 *
 * <p>{@code failingStatuses} : statuts 4xx qui trahissent une panne du service ou de notre
 * accès (clé refusée, quota, crédit épuisé). Les autres 4xx sont des réponses normales (carte
 * refusée, session inconnue) et ne rendent pas un service « en panne ». Tout 5xx est un échec.
 */
public enum ObservedService {
    SERVER(Set.of(), 2_000),
    DATABASE(Set.of(), 500),
    STRIPE(Set.of(401, 429), 5_000),
    MOBILE_MONEY(Set.of(401, 403, 429), 5_000),
    IDENTITY(Set.of(401, 402, 403, 429), 5_000),
    STORAGE(Set.of(401, 403, 429), 5_000),
    NOTIFICATIONS(Set.of(), 5_000),
    MESSAGING(Set.of(), 5_000),
    MESSAGE_FUNCTION(Set.of(401, 403), 5_000),
    EMAIL(Set.of(401, 403, 429), 5_000),
    /** Twilio et Africa's Talking. Un 429 de Verify vise un numéro qui insiste, pas notre compte. */
    SMS(Set.of(401, 403), 5_000),
    /** Appels audio et vidéo (Stream). */
    CALLS(Set.of(401, 403, 429), 5_000),
    /** Recherche d'adresses (Google Places). */
    ADDRESSES(Set.of(401, 403, 429), 5_000),
    /** Prix des vols (Travelpayouts). */
    FLIGHTS(Set.of(401, 403, 429), 5_000),
    /** Fournisseurs d'intelligence artificielle de l'assistant. */
    ASSISTANT(Set.of(), 15_000),
    /** Petits services réunis : alertes Telegram, taux de change de la BCE, PostHog. */
    OTHER(Set.of(401, 403, 429), 5_000);

    private final Set<Integer> failingStatuses;
    private final long slowMs;

    ObservedService(Set<Integer> failingStatuses, long slowMs) {
        this.failingStatuses = failingStatuses;
        this.slowMs = slowMs;
    }

    public boolean isFailure(int httpStatus) {
        return httpStatus >= 500 || failingStatuses.contains(httpStatus);
    }

    /** Durée moyenne à partir de laquelle le service est dit « lent ». */
    public long slowMs() {
        return slowMs;
    }
}
