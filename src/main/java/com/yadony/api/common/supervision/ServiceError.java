package com.yadony.api.common.supervision;

import java.time.Instant;

/**
 * Une erreur montrée à l'administrateur. Aucune donnée personnelle : {@code route} est le
 * modèle de la route ({@code /bids/{bidId}}), jamais l'URL appelée, et {@code code} un statut
 * HTTP ou un type d'erreur, jamais un message.
 */
public record ServiceError(long id, Instant at, ObservedService service, String code,
                           String requestId, String method, String route, Integer httpStatus) {

    ServiceError withRequest(String method, String route, int httpStatus) {
        return new ServiceError(id, at, service, code, requestId, method, route, httpStatus);
    }
}
