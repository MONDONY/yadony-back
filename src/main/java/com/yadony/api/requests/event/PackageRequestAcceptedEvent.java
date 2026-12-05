package com.yadony.api.requests.event;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

public record PackageRequestAcceptedEvent(
    UUID threadId, UUID packageRequestId,
    UUID senderId, UUID travelerId,
    BigDecimal agreedPriceEur,
    UUID travelerAnnouncementId,
    BigDecimal weightKg,
    String description,
    String contentCategory,
    String paymentIntentId,
    String recipientName,
    String recipientPhone,
    LocalDateTime disclaimerSignedAt,
    String disclaimerSignedIp,
    com.yadony.api.payments.cash.PaymentMethod paymentMethod,
    /** Clés S3 des photos colis de la demande (package_requests/…) à copier vers le bid. */
    java.util.List<String> photoObjectKeys,
    /**
     * "WALLET"/"CARD" si la commission Yadony a été prélevée au voyageur pour ce thread
     * CASH (cf. {@code NegotiationThreadEntity.commissionChargedVia}), null sinon
     * (STRIPE — pas de prélèvement commission ici). Permet au bid matérialisé de savoir
     * comment rembourser si le bid est annulé avant remise (cf. BidCancelledCommissionRefundListener).
     */
    String commissionChargedVia,
    /**
     * Code promo appliqué par l'expéditeur au paiement (null si aucun) et taux de
     * commission effectivement retenu — stampés sur le thread par
     * {@code NegotiationService.recordAppliedPromo}. Consommés par
     * {@code ThreadAcceptedBidListener} pour déclencher le rachat (redeem) une fois
     * le bid matérialisé, seul point où un bid_id existe pour la contrainte
     * UNIQUE(promo_code_id, bid_id) de {@code promo_redemptions}.
     */
    String promoCode,
    BigDecimal commissionRate,
    /** Devise du fil : {@code agreedPriceEur} (net) est exprimé dans cette devise, pas en euros. */
    String currency,
    /** Grille de commission figée sur le fil ; recopiée sur le bid matérialisé (null : chemin hérité). */
    UUID commissionGridId,
    /**
     * Fil à grille dont l'expéditeur a payé la commission (carte, mobile money) : son total,
     * frais compris, calculé au scellement comme par les rails, avant que le code promo ne soit
     * racheté (le revalider ensuite le ferait échouer et annoncerait un total sans la remise).
     * {@code null} sans grille (brut hérité recalculé depuis {@link #commissionRate}) et en
     * espèces (la commission est prélevée au voyageur, l'expéditeur paie le net).
     */
    BigDecimal senderGross,
    /**
     * Taille du colis de la demande (S, M, L, XL), {@code null} sans taille : écrite sur le bid
     * matérialisé par {@code ThreadAcceptedBidListener} (le bid d'une négociation n'est créé que là).
     */
    com.yadony.api.matching.ItemSize itemSize,
    /**
     * Volume du colis de la demande (m³, calculé par le serveur depuis ses dimensions), {@code null} sans
     * dimensions : écrit sur le bid matérialisé quand le trajet lié est vendu au m³, où il prend la place.
     */
    java.math.BigDecimal volumeM3,
    /**
     * Valeur estimée du colis saisie sur la demande, dans {@link #parcelValueCurrency} (la devise de
     * la valeur, qui peut différer de celle du fil). {@code null} pour une demande d'avant la valeur.
     */
    BigDecimal parcelValueAmount,
    String parcelValueCurrency,
    /** Équivalent en euros de la valeur, figé à la saisie ; {@code null} sans valeur. */
    BigDecimal parcelValueEur,
    /** Heure de la signature douane (valeur au-dessus du seuil seulement) ; {@code null} sinon. */
    LocalDateTime customsRiskAcknowledgedAt
) {
    /** Sans valeur du colis : la forme d'avant la déclaration douane (anciens appelants de test). */
    public PackageRequestAcceptedEvent(UUID threadId, UUID packageRequestId, UUID senderId,
                                       UUID travelerId, BigDecimal agreedPriceEur,
                                       UUID travelerAnnouncementId, BigDecimal weightKg,
                                       String description, String contentCategory,
                                       String paymentIntentId, String recipientName,
                                       String recipientPhone, LocalDateTime disclaimerSignedAt,
                                       String disclaimerSignedIp,
                                       com.yadony.api.payments.cash.PaymentMethod paymentMethod,
                                       java.util.List<String> photoObjectKeys,
                                       String commissionChargedVia, String promoCode,
                                       BigDecimal commissionRate, String currency,
                                       UUID commissionGridId, BigDecimal senderGross,
                                       com.yadony.api.matching.ItemSize itemSize,
                                       java.math.BigDecimal volumeM3) {
        this(threadId, packageRequestId, senderId, travelerId, agreedPriceEur,
                travelerAnnouncementId, weightKg, description, contentCategory, paymentIntentId,
                recipientName, recipientPhone, disclaimerSignedAt, disclaimerSignedIp,
                paymentMethod, photoObjectKeys, commissionChargedVia, promoCode, commissionRate,
                currency, commissionGridId, senderGross, itemSize, volumeM3,
                null, null, null, null);
    }

    /** Sans volume : la forme d'avant le bateau au m³ (anciens appelants de test). */
    public PackageRequestAcceptedEvent(UUID threadId, UUID packageRequestId, UUID senderId,
                                       UUID travelerId, BigDecimal agreedPriceEur,
                                       UUID travelerAnnouncementId, BigDecimal weightKg,
                                       String description, String contentCategory,
                                       String paymentIntentId, String recipientName,
                                       String recipientPhone, LocalDateTime disclaimerSignedAt,
                                       String disclaimerSignedIp,
                                       com.yadony.api.payments.cash.PaymentMethod paymentMethod,
                                       java.util.List<String> photoObjectKeys,
                                       String commissionChargedVia, String promoCode,
                                       BigDecimal commissionRate, String currency,
                                       UUID commissionGridId, BigDecimal senderGross,
                                       com.yadony.api.matching.ItemSize itemSize) {
        this(threadId, packageRequestId, senderId, travelerId, agreedPriceEur,
                travelerAnnouncementId, weightKg, description, contentCategory, paymentIntentId,
                recipientName, recipientPhone, disclaimerSignedAt, disclaimerSignedIp,
                paymentMethod, photoObjectKeys, commissionChargedVia, promoCode, commissionRate,
                currency, commissionGridId, senderGross, itemSize, null);
    }

    /** Sans taille : la forme d'avant la taille du colis (anciens appelants de test). */
    public PackageRequestAcceptedEvent(UUID threadId, UUID packageRequestId, UUID senderId,
                                       UUID travelerId, BigDecimal agreedPriceEur,
                                       UUID travelerAnnouncementId, BigDecimal weightKg,
                                       String description, String contentCategory,
                                       String paymentIntentId, String recipientName,
                                       String recipientPhone, LocalDateTime disclaimerSignedAt,
                                       String disclaimerSignedIp,
                                       com.yadony.api.payments.cash.PaymentMethod paymentMethod,
                                       java.util.List<String> photoObjectKeys,
                                       String commissionChargedVia, String promoCode,
                                       BigDecimal commissionRate, String currency,
                                       UUID commissionGridId, BigDecimal senderGross) {
        this(threadId, packageRequestId, senderId, travelerId, agreedPriceEur,
                travelerAnnouncementId, weightKg, description, contentCategory, paymentIntentId,
                recipientName, recipientPhone, disclaimerSignedAt, disclaimerSignedIp,
                paymentMethod, photoObjectKeys, commissionChargedVia, promoCode, commissionRate,
                currency, commissionGridId, senderGross, (com.yadony.api.matching.ItemSize) null);
    }

    /** Sans devise : euros (anciens appelants de test). */
    public PackageRequestAcceptedEvent(UUID threadId, UUID packageRequestId, UUID senderId,
                                       UUID travelerId, BigDecimal agreedPriceEur,
                                       UUID travelerAnnouncementId, BigDecimal weightKg,
                                       String description, String contentCategory,
                                       String paymentIntentId, String recipientName,
                                       String recipientPhone, LocalDateTime disclaimerSignedAt,
                                       String disclaimerSignedIp,
                                       com.yadony.api.payments.cash.PaymentMethod paymentMethod,
                                       java.util.List<String> photoObjectKeys,
                                       String commissionChargedVia, String promoCode,
                                       BigDecimal commissionRate) {
        this(threadId, packageRequestId, senderId, travelerId, agreedPriceEur,
                travelerAnnouncementId, weightKg, description, contentCategory, paymentIntentId,
                recipientName, recipientPhone, disclaimerSignedAt, disclaimerSignedIp,
                paymentMethod, photoObjectKeys, commissionChargedVia, promoCode, commissionRate,
                null, null, null, (com.yadony.api.matching.ItemSize) null);
    }
}
