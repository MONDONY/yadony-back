package com.yadony.api.common.rewards;

import java.util.UUID;

/**
 * L'attente d'une personne qui a choisi le rappel est finie : publié une seule fois par attente, dans la transaction
 * qui réserve ce rappel. Le paquet {@code notifications} envoie le push après le commit.
 *
 * @param userId   le compte à prévenir
 * @param seriesId la série de chances rouverte
 */
public record WheelReadyEvent(UUID userId, UUID seriesId) {
}
