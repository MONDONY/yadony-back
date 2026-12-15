package com.yadony.api.matching.events;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Paiement carte d'un colis autorisé : le colis vient de passer {@code AWAITING_PAYMENT → PAYMENT_ESCROWED}
 * ({@code PaymentService.promoteBid}, écriture conditionnelle, donc publié une seule fois par colis, que la
 * promotion vienne de {@code confirm-payment}, du webhook Stripe, de l'auto-réparation du checkout ou de la
 * resynchronisation admin).
 *
 * <p>{@link #isNegotiated()} : le prix a été convenu dans le fil de négociation du trajet
 * ({@code bids.negotiated_gross_eur} posé), colis ordinaire ou achat en ligne. Le voyageur a déjà accepté ce prix :
 * il n'a pas de « nouvelle demande » à découvrir, il apprend que l'expéditeur a payé le transport.
 */
public class BidCreatedEvent {
    private final UUID bidId;
    private final UUID announcementId;
    private final UUID travelerId;
    private final UUID senderId;
    private final String senderFirstName;
    private final BigDecimal weightKg;
    private final String corridor;
    private final boolean negotiated;

    public BidCreatedEvent(UUID bidId, UUID announcementId, UUID travelerId, UUID senderId,
                           String senderFirstName, BigDecimal weightKg, String corridor) {
        this(bidId, announcementId, travelerId, senderId, senderFirstName, weightKg, corridor, false);
    }

    public BidCreatedEvent(UUID bidId, UUID announcementId, UUID travelerId, UUID senderId,
                           String senderFirstName, BigDecimal weightKg, String corridor, boolean negotiated) {
        this.bidId = bidId;
        this.announcementId = announcementId;
        this.travelerId = travelerId;
        this.senderId = senderId;
        this.senderFirstName = senderFirstName;
        this.weightKg = weightKg;
        this.corridor = corridor;
        this.negotiated = negotiated;
    }

    public UUID getBidId()            { return bidId; }
    public UUID getAnnouncementId()   { return announcementId; }
    public UUID getTravelerId()       { return travelerId; }
    public UUID getSenderId()         { return senderId; }
    public String getSenderFirstName(){ return senderFirstName; }
    public BigDecimal getWeightKg()   { return weightKg; }
    public String getCorridor()       { return corridor; }
    public boolean isNegotiated()     { return negotiated; }
}
