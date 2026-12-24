package com.yadony.api.shopping.events;

import java.util.UUID;

/**
 * Le client d'un achat resté à quai a choisi d'attendre le prochain voyage. {@code notifications/} prévient le voyageur
 * après le commit. Aucun montant ni donnée personnelle.
 */
public record ShoppingWaitChosenEvent(UUID bidId, UUID senderId, UUID travelerId) {
}
