package com.yadony.api.shopping.events;

import java.util.UUID;

/**
 * Un colis achat en ligne n'était pas encore reçu par le voyageur au départ de son trajet : il est reporté (il reste
 * accepté, annulable sans frais). {@code announcementId} est le trajet qui vient de partir. {@code notifications/}
 * prévient l'expéditeur et le voyageur après le commit ; {@code matching/} relance le contrôle de fin du trajet, qu'un
 * colis reporté ne retient plus. Aucun montant ni donnée personnelle.
 */
public record ShoppingParcelDeferredEvent(UUID bidId, UUID senderId, UUID travelerId, UUID announcementId) {
}
