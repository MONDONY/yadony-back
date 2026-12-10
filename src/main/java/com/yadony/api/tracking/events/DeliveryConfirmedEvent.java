package com.yadony.api.tracking.events;

import java.util.UUID;

/**
 * Published by the tracking service when a delivery is confirmed.
 * The payments package listens to this event to capture the escrow.
 */
public class DeliveryConfirmedEvent {

    private final UUID bidId;
    private final UUID senderId;
    private final UUID travelerId;
    private final boolean confirmedByTraveler;

    /** Livraison dont on ne sait pas qu'elle vient d'un scan du voyageur (déclaration, admin) : {@code false}. */
    public DeliveryConfirmedEvent(UUID bidId, UUID senderId, UUID travelerId) {
        this(bidId, senderId, travelerId, false);
    }

    /**
     * @param confirmedByTraveler vrai quand le voyageur lui-même a scanné (QR ou saisie du numéro) l'arrivée du
     *                            colis : ni déclaration confirmée, ni décision admin, ni magasinier.
     */
    public DeliveryConfirmedEvent(UUID bidId, UUID senderId, UUID travelerId, boolean confirmedByTraveler) {
        this.bidId = bidId;
        this.senderId = senderId;
        this.travelerId = travelerId;
        this.confirmedByTraveler = confirmedByTraveler;
    }

    public UUID getBidId()      { return bidId; }
    public UUID getSenderId()   { return senderId; }
    public UUID getTravelerId() { return travelerId; }
    public boolean isConfirmedByTraveler() { return confirmedByTraveler; }
}
