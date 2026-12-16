package com.yadony.api.cancellation.events;

import java.util.UUID;

/**
 * Garde échue sans livraison ni contestation en cours : le colis passe « non réclamé »
 * (FLUTTER-E2). Publié une seule fois par colis (claim atomique sur
 * {@code cancellations.unclaimed_at}).
 *
 * <p>Écouté par {@code payments.DeliveryEventListener}, qui libère le net au voyageur par les
 * mêmes mécanismes que la livraison (claim ESCROW → RELEASED, Transfer Connect ou payout
 * pawaPay) : c'est, avec le force-release admin, la seule libération autorisée sans
 * {@code DeliveryConfirmedEvent} (décision produit FLUTTER-E2). Écouté aussi par
 * {@code NotificationDispatcher}.
 *
 * <p>{@code cashOnDelivery} : commande en ligne payée en espèces à la livraison (shopping lot 4,
 * {@code CashOnDelivery.applies}). Personne n'a payé : les textes ne disent jamais « paiement libéré », et la
 * commission avancée par le voyageur lui est rendue ({@code BidCancelledCommissionRefundListener#onParcelUnclaimed},
 * qui relit le colis lui-même).
 */
public record ParcelUnclaimedEvent(UUID bidId, UUID senderId, UUID travelerId, UUID cancellationId,
                                   boolean cashOnDelivery) {

    /** Colis payé en ligne ou colis ordinaire. */
    public ParcelUnclaimedEvent(UUID bidId, UUID senderId, UUID travelerId, UUID cancellationId) {
        this(bidId, senderId, travelerId, cancellationId, false);
    }
}
