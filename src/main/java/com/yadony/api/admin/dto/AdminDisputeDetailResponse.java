package com.yadony.api.admin.dto;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.UUID;

public record AdminDisputeDetailResponse(
    UUID id, UUID bidId, String type, String status,
    String senderName, String travelerName,
    boolean refundFrozen, LocalDateTime createdAt,
    String resolution, OffsetDateTime resolvedAt, String resolutionNote,
    UUID beneficiaryUserId,
    /** Versement fonds de garantie : montant en centièmes et devise, null tant qu'aucun n'a été fait. */
    Long guaranteeAmountCents,
    String guaranteeCurrency,
    /** Parties du litige, pour désigner le bénéficiaire d'un fonds de garantie. */
    UUID senderId,
    UUID travelerId,
    /** Devise du colis (bid), celle d'un fonds de garantie ; null sans bid. */
    String bidCurrency,
    /** Partage décidé (V301, FLUTTER-E2), null sans partage. */
    java.math.BigDecimal senderRefundAmount,
    java.math.BigDecimal travelerPayoutAmount,
    String splitCurrency,
    /** Exécution du partage chez Stripe, null sans partage. */
    AdminDisputeSplitResponse split,
    /** Montant du colis (paiement, à défaut prix négocié), dans la devise du colis ; null sans colis. */
    java.math.BigDecimal amount,
    /** Statut actuel du colis lié au litige ; null sans colis. */
    String bidStatus,
    /** Vrai si l'admin peut décider du colis ({@code POST /parcel-decision}) : type éligible, colis lié, litige ouvert. */
    boolean parcelDecisionAllowed,
    /** Décisions acceptées pour le statut actuel du colis (HANDED_OVER, DELIVERED, NOT_HANDED_OVER) ; vide sinon. */
    java.util.List<String> allowedParcelDecisions,
    /** Déclarations de remise et de livraison du colis, les plus récentes d'abord ; vide sans colis. */
    java.util.List<AdminDisputeDeclarationResponse> declarations
) {}
