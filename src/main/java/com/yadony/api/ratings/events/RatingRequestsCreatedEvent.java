package com.yadony.api.ratings.events;

import java.util.UUID;

/**
 * Publié seulement quand la demande du voyageur (voyageur vers expéditeur) est à donner (PENDING, hors litige).
 * Les demandes d'avis d'une livraison sont créées (et commitées). Les écouteurs d'autres packages, comme les
 * notifications, réagissent après commit : la demande existe alors pour de bon.
 *
 * @param confirmedByTraveler vrai quand le voyageur a lui-même scanné la livraison : il sait déjà que le colis est
 *                            arrivé, on ne le lui annonce pas
 */
public record RatingRequestsCreatedEvent(UUID bidId, UUID senderId, UUID travelerId, boolean confirmedByTraveler) {
}
