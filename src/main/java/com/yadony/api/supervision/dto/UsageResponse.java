package com.yadony.api.supervision.dto;

import com.yadony.api.common.supervision.ObservedService;

import java.time.Instant;
import java.util.List;

/**
 * Sollicitations des services sur une période, le plus sollicité d'abord.
 *
 * @param available     faux tant que l'historique n'est pas prêt
 * @param since         début de l'historique : avant, zéro veut dire « on ne sait pas »
 * @param bucketSeconds durée d'une barre des courbes
 */
public record UsageResponse(boolean available, Instant since, Instant from, Instant to, long bucketSeconds,
                            List<ServiceUsage> services) {

    /** @param averageMs null pour la base, comptée en requêtes SQL */
    public record ServiceUsage(ObservedService service, long calls, long failures, Long averageMs,
                               List<Long> series) {
    }
}
