package com.yadony.api.disputes.events;

import java.util.UUID;

/**
 * Décision finale prise par l'administration sur un litige. {@code disputeType} est le type du litige résolu : il
 * permet de clore les déclarations de remise ou de livraison qui l'avaient ouvert.
 */
public record DisputeResolvedEvent(
        UUID disputeId,
        UUID bidId,
        UUID senderId,
        UUID travelerId,
        String resolution,
        String disputeType) {
}
