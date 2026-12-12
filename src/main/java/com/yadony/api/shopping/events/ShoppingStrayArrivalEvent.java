package com.yadony.api.shopping.events;

import java.util.UUID;

/**
 * Un achat en ligne est chez le voyageur alors que le colis ne partira plus : soit le voyageur déclare un carton arrivé
 * après l'annulation ou le refus ({@code POST /bids/{bidId}/shopping/stray-arrival}), soit l'achat avait déjà été reçu
 * quand le colis s'est terminé (annulation par l'une ou l'autre partie, refus, trajet annulé, report échu :
 * {@code ShoppingParcelClosure}). L'objet est à rendre à l'expéditeur : {@code notifications/} prévient l'expéditeur
 * (délai de retrait) et {@code admin/} alerte le support, après le commit. Aucune adresse ni donnée personnelle.
 */
public record ShoppingStrayArrivalEvent(UUID bidId, UUID senderId, UUID travelerId) {
}
