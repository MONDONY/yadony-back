package com.yadony.api.tracking.declaration.events;

import java.util.UUID;

/**
 * Une partie a retiré sa contestation (ou changé de réponse) : le litige du type donné, ouvert par
 * une déclaration de remise ou de livraison, n'a plus d'objet. Écouté par {@code disputes/}, qui le
 * ferme s'il est encore ouvert.
 *
 * @param bidId       colis concerné
 * @param disputeType type du litige à fermer (l'un des types de déclaration de {@code DisputeTypes})
 * @param actorId     partie qui a retiré sa position
 */
public record DeclarationDisputeWithdrawnEvent(UUID bidId, String disputeType, UUID actorId) {
}
