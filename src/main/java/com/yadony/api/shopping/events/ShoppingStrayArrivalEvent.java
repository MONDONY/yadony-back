package com.yadony.api.shopping.events;

import java.util.UUID;

/**
 * Un carton est arrivé chez le voyageur alors que le colis achat en ligne est annulé ou refusé : soit le voyageur le
 * déclare ({@code POST /bids/{bidId}/shopping/stray-arrival}), soit un report échu et annulé avait déjà été reçu par
 * lui. L'objet est à rendre à l'expéditeur : {@code notifications/} prévient l'expéditeur (délai de retrait) et
 * {@code admin/} alerte le support, après le commit. Aucune adresse ni donnée personnelle.
 */
public record ShoppingStrayArrivalEvent(UUID bidId, UUID senderId, UUID travelerId) {
}
