package com.yadony.api.tracking.dto;

/**
 * Remise des colis au voyageur en lot : {@code handedOver} colis remis par cet appel, {@code alreadyDone} colis du
 * trajet déjà en route (rien de créé pour eux).
 */
public record HandoverBatchResponse(int handedOver, int alreadyDone) {
}
