package com.yadony.api.supervision.dto;

import com.yadony.api.common.supervision.ServiceError;
import com.yadony.api.common.supervision.ServiceHealth;

import java.time.Instant;
import java.util.List;

/**
 * État des services et dernières erreurs pour la page « En direct ».
 *
 * @param startedAt début du suivi : compteurs et erreurs repartent de zéro au redémarrage
 * @param checking  vrai tant qu'une vérification lancée par cet appel est en cours
 */
public record SupervisionResponse(Instant generatedAt, Instant startedAt, boolean checking,
                                  List<ServiceHealth> services, List<ServiceError> errors) {
}
