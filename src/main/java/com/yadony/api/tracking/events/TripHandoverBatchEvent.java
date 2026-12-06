package com.yadony.api.tracking.events;

import java.util.UUID;

/**
 * Lot « Remettre les N colis » / « J'ai pris les colis » ({@code POST /tracking/announcements/{id}/handover-to-carrier})
 * passé, publié une fois par appel dans la transaction du lot, même quand aucun colis Yadony n'y était à remettre.
 * {@code externalparcels/} y fait passer ses colis du magasin de départ au voyageur, après le commit : un échec de
 * son côté ne défait jamais la remise des colis payés.
 *
 * @param actorId auteur du lot (créateur, porteur ou magasinier du magasin de départ), droit déjà vérifié par le lot
 */
public record TripHandoverBatchEvent(UUID announcementId, UUID actorId) {
}
