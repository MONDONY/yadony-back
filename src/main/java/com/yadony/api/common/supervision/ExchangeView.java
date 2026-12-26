package com.yadony.api.common.supervision;

import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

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

    /**
     * Services à qui cet échange a parlé, pour le filtre de la console : ses étapes, la base s'il l'a
     * lue, et ceux d'où il vient (une réponse de Didit concerne Didit).
     */
    public Set<ObservedService> services() {
        Set<ObservedService> services = EnumSet.noneOf(ObservedService.class);
        steps.forEach(s -> services.add(s.service()));
        if (sqlCount > 0) {
            services.add(ObservedService.DATABASE);
        }
        if (kind == ExchangeKind.MESSAGE_SENT) {
            services.add(ObservedService.MESSAGING);
            services.add(ObservedService.MESSAGE_FUNCTION);
        }
        switch (origin) {
            case STRIPE -> services.add(ObservedService.STRIPE);
            case MOBILE_MONEY -> services.add(ObservedService.MOBILE_MONEY);
            case IDENTITY -> services.add(ObservedService.IDENTITY);
            default -> { }
        }
        return services;
    }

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
