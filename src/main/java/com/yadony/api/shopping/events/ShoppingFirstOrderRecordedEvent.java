package com.yadony.api.shopping.events;

import java.util.UUID;

/**
 * L'expéditeur d'un colis achat en ligne vient d'enregistrer sa première commande (la fiche n'en portait aucune).
 * {@code notifications/} prévient le voyageur après le commit. Aucun numéro de commande ni montant : le push n'en dit
 * rien, et l'événement n'a pas à les porter.
 */
public record ShoppingFirstOrderRecordedEvent(UUID bidId, UUID senderId, UUID travelerId) {
}
