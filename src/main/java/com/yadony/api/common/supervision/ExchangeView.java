package com.yadony.api.common.supervision;

import java.time.Instant;
import java.util.List;

/**
 * Un échange tel que la console le montre. Aucune donnée personnelle : {@code route} est le modèle
 * de la route, jamais l'URL appelée, et rien n'identifie une personne, un colis ou un paiement.
 *
 * @param id       numéro d'ordre, propre à ce serveur
 * @param kind     action reconnue, null pour une route hors liste
 * @param sqlCount nombre de requêtes SQL ; leur durée n'est pas mesurée
 */
public record ExchangeView(long id, String requestId, Instant at, ExchangeKind kind, ExchangeOrigin origin,
                           String method, String route, int httpStatus, long durationMs, Result result,
                           int sqlCount, List<Step> steps) {

    public enum Result {
        DONE,
        /** Refus normal (4xx) : carte refusée, place prise, saisie invalide. Pas une panne. */
        REFUSED,
        /** L'action est faite, mais un service a échoué en chemin (notification non partie). */
        INCOMPLETE,
        FAILED
    }

    /**
     * Passage par un service. Plusieurs appels au même service font une seule étape.
     *
     * @param startMs  début, compté depuis l'arrivée de la requête
     * @param calls    nombre d'appels, échecs compris
     * @param deferred vrai quand l'étape a eu lieu après la réponse au client
     */
    public record Step(ObservedService service, long startMs, long durationMs, int calls, int failures,
                       String code, boolean deferred) {
    }
}
