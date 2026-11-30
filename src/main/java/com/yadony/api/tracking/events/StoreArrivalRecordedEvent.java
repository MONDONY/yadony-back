package com.yadony.api.tracking.events;

import java.util.UUID;

/**
 * Un colis vient d'être reçu au magasin d'arrivée ({@code STORE_ARRIVAL}, passage 3, spec §6). Publié une fois par
 * colis, dans la transaction du scan. {@code matching/} y fait, une seule fois pour le trajet, ce que fait
 * {@code markArrived} au trajet (point tranché 3) : instructions de retrait du magasin si elles sont vides, trajet
 * fermé aux nouveaux colis.
 *
 * @param storeId magasin où le colis a été reçu ({@code tracking_events.store_id})
 * @param actorId auteur du scan (créateur, porteur ou magasinier)
 */
public record StoreArrivalRecordedEvent(UUID announcementId, UUID bidId, UUID storeId, UUID actorId) {
}
