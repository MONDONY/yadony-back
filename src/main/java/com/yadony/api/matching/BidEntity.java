package com.yadony.api.matching;

import com.yadony.api.common.BaseEntity;
import com.yadony.api.payments.cash.CommissionChargedVia;
import com.yadony.api.payments.cash.CommissionStatus;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.matching.BidPricingMode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import org.hibernate.annotations.Where;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

@Entity
@Table(name = "bids")
@Where(clause = "deleted_at IS NULL")
public class BidEntity extends BaseEntity {

    // Colis déjà compté dans users.total_deliveries du voyageur (idempotence du compteur).
    @org.hibernate.annotations.ColumnDefault("false")
    @Column(name = "delivery_counted", nullable = false)
    private boolean deliveryCounted = false;

    @Column(name = "announcement_id", nullable = false)
    private UUID announcementId;

    @Column(name = "sender_id", nullable = false)
    private UUID senderId;

    @Column(name = "weight_kg", precision = 8, scale = 2)
    private BigDecimal weightKg;

    /** Taille du colis S à XL (V381). Null = non renseignée (anciennes apps, trajets hors route). */
    @Enumerated(EnumType.STRING)
    @Column(name = "item_size", length = 2)
    private ItemSize itemSize;

    /** Volume réservé en m³ (V382, bateau). Null hors bateau. */
    @Column(name = "volume_m3", precision = 8, scale = 3)
    private BigDecimal volumeM3;

    /**
     * Volume réellement retiré du trajet au m³ par ce colis (V385), posé à la réservation, remis à 0 au rendu. Inférieur
     * à {@link #volumeM3} pour un colis surréservé ; nul avant V385 ou si rien n'a été pris ({@link TripCapacity}).
     */
    @Column(name = "capacity_reserved_volume_m3", precision = 8, scale = 3)
    private BigDecimal capacityReservedVolumeM3;

    /**
     * Kilos réellement retirés du trajet par ce colis (V440), posés seulement quand il a pris moins que son poids (fil
     * déjà payé, trajet rempli entre-temps). Nul sinon : tout le poids a été pris ({@link TripCapacity}).
     */
    @Column(name = "capacity_reserved_kg", precision = 8, scale = 2)
    private BigDecimal capacityReservedKg;

    /** Net négocié figé (= prix d'accord du thread) pour un bid issu d'une
     * demande. Prime sur le tarif de l'annonce dans le calcul d'affichage,
     * qui peut dériver. Null pour un bid d'offre directe. */
    @Column(name = "negotiated_net_eur", precision = 10, scale = 2)
    private BigDecimal negotiatedNetEur;

    /** Brut figé à l'accord : ce que l'expéditeur paie. Le net voyageur vit dans
     *  {@link #negotiatedNetEur}. L'invariant net + commission = brut est garanti
     *  au centime par {@code BidNegotiationPricing}. Null hors négociation. */
    @Column(name = "negotiated_gross_eur", precision = 10, scale = 2)
    private BigDecimal negotiatedGrossEur;

    /** Nombre de propositions échangées sur ce fil (PROPOSAL + COUNTER). */
    @Column(name = "negotiation_round", nullable = false, columnDefinition = "int default 0")
    private int negotiationRound = 0;

    @Column(name = "sender_last_read_at")
    private LocalDateTime senderLastReadAt;

    @Column(name = "traveler_last_read_at")
    private LocalDateTime travelerLastReadAt;

    /*
     * Rangement et retrait de la discussion de prix, côté de chaque participant
     * (FLUTTER-EJ, V293) — même modèle que ConversationEntity. Jamais écrites par un
     * save() : seules les mises à jour ciblées de BidRepository les posent. Le bid
     * vit bien après sa discussion (paiement, remise, livraison) : un flux qui le
     * sauvegarde après l'avoir chargé avant l'archivage réécrirait sinon NULL.
     */
    @Column(name = "negotiation_sender_archived_at", insertable = false, updatable = false)
    private LocalDateTime negotiationSenderArchivedAt;

    @Column(name = "negotiation_traveler_archived_at", insertable = false, updatable = false)
    private LocalDateTime negotiationTravelerArchivedAt;

    @Column(name = "negotiation_sender_hidden_at", insertable = false, updatable = false)
    private LocalDateTime negotiationSenderHiddenAt;

    @Column(name = "negotiation_traveler_hidden_at", insertable = false, updatable = false)
    private LocalDateTime negotiationTravelerHiddenAt;

    /**
     * If non-null, this bid was created from the package_request marketplace
     * flow (NegotiationThread → ACCEPTED) rather than the classic announce-bid flow.
     * Lets PackageRequest.completeDetails sync recipient + declared value
     * back onto the bid.
     */
    @Column(name = "linked_negotiation_thread_id")
    private UUID linkedNegotiationThreadId;

    @Column(name = "description", columnDefinition = "TEXT")
    private String description;

    // Colonne élargie en TEXT par V171 (multi-sélection canonique jointe par virgule
    // peut dépasser 255) — columnDefinition reflète le vrai type DB (length est
    // trompeur : Hibernate ne le valide pas au runtime, mais un DDL futur s'y fierait).
    @Column(name = "content_category", columnDefinition = "TEXT")
    private String contentCategory;

    @Column(name = "recipient_name", length = 200)
    private String recipientName;

    @Column(name = "recipient_phone", length = 30)
    private String recipientPhone;

    /** Compte Yadony désigné comme destinataire par identifiant (V396). Null = destinataire saisi à la main. */
    @Column(name = "recipient_user_id")
    private UUID recipientUserId;

    @Column(name = "parcel_value_amount", precision = 14, scale = 2)
    private BigDecimal parcelValueAmount;

    @Column(name = "parcel_value_currency", length = 3)
    private String parcelValueCurrency;

    @Column(name = "parcel_value_eur", precision = 14, scale = 4)
    private BigDecimal parcelValueEur;

    @Column(name = "customs_risk_acknowledged_at")
    private LocalDateTime customsRiskAcknowledgedAt;

    @Column(name = "disclaimer_signed_at")
    private LocalDateTime disclaimerSignedAt;

    @Column(name = "disclaimer_signed_ip", length = 45)
    private String disclaimerSignedIp;

    @Column(name = "status", nullable = false, length = 20)
    @Enumerated(EnumType.STRING)
    private BidStatus status = BidStatus.PENDING;

    @Column(name = "currency", nullable = false, length = 3)
    private String currency = "EUR";

    @Column(name = "qr_token", unique = true, length = 255)
    private String qrToken;

    @Column(name = "tracking_number", unique = true, length = 12)
    private String trackingNumber;

    @Column(name = "tracking_token", unique = true, length = 36)
    private String trackingToken;

    /**
     * Marqueur posé dans {@code rejectionReason} quand un bid passe en REJECTED
     * parce que son annonce est supprimée (et non refusé explicitement par le
     * voyageur). Permet d'exclure ces rejets « techniques » du taux d'acceptation.
     */
    public static final String REJECTION_ANNOUNCEMENT_DELETED = "ANNOUNCEMENT_DELETED";

    /**
     * Marqueur posé dans {@code rejectionReason} quand l'absence de l'expéditeur à la remise
     * est confirmée (confirmation, délai de contestation écoulé ou arbitrage admin) et que le
     * bid passe en CANCELLED (FLUTTER-QQ). Ferme le contact sans la fenêtre de 48 h des autres
     * annulations ({@link ContactWindow#isRecentlyCancelled}) et met la conversation du colis en
     * lecture seule pour les deux parties.
     */
    public static final String REJECTION_SENDER_NO_SHOW = "SENDER_NO_SHOW";

    /**
     * Marqueurs posés dans {@code rejectionReason} quand l'équipe Yadony annule le colis
     * (FLUTTER-R4) : l'app affiche « Annulé par l'équipe Yadony », avec le motif public
     * « voyageur injoignable » pour {@code TRAVELER_UNAVAILABLE}, et propose de contacter le
     * support. Les autres motifs (fraude, contenu interdit…) restent internes : marqueur générique.
     */
    public static final String REJECTION_TEAM_TRAVELER_UNAVAILABLE = "TEAM_TRAVELER_UNAVAILABLE";
    public static final String REJECTION_TEAM_CANCELLED = "TEAM_CANCELLED";

    @Column(name = "rejection_reason", columnDefinition = "TEXT")
    private String rejectionReason;

    @Column(name = "handover_location", columnDefinition = "TEXT")
    private String handoverLocation;

    @Column(name = "handover_deadline")
    private LocalDateTime handoverDeadline;

    @Column(name = "voyageur_confirmed", nullable = false)
    private boolean voyageurConfirmed = false;

    @Column(name = "confirmation_code", length = 6)
    private String confirmationCode;

    @Column(name = "confirmation_code_expiry")
    private LocalDateTime confirmationCodeExpiry;

    @Column(name = "confirmation_code_attempts", nullable = false)
    private int confirmationCodeAttempts = 0;

    @Column(name = "confirmation_code_refresh_count", nullable = false)
    private int confirmationCodeRefreshCount = 0;

    @Column(name = "confirmation_code_refresh_window_start")
    private LocalDateTime confirmationCodeRefreshWindowStart;

    @Column(name = "confirmation_code_public_enabled", nullable = false)
    private boolean confirmationCodePublicEnabled = false;

    // Code de retour (annulation après remise, D7) — détenu par l'expéditeur,
    // saisi par le voyageur pour confirmer la restitution du colis.
    @Column(name = "return_code", length = 6)
    private String returnCode;

    @Column(name = "return_code_expiry")
    private LocalDateTime returnCodeExpiry;

    @Column(name = "return_code_attempts", nullable = false)
    private int returnCodeAttempts = 0;

    @Column(name = "return_deadline")
    private LocalDateTime returnDeadline;

    @Column(name = "returned_at")
    private LocalDateTime returnedAt;

    @Column(name = "return_warning_sent_at")
    private LocalDateTime returnWarningSentAt;

    @Column(name = "return_expired_notified_at")
    private LocalDateTime returnExpiredNotifiedAt;

    @Column(name = "h2_alert_sent_at")
    private LocalDateTime h2AlertSentAt;

    @Column(name = "deleted_by_sender", nullable = false)
    private boolean deletedBySender = false;

    @Column(name = "deleted_by_traveler", nullable = false)
    private boolean deletedByTraveler = false;

    @Column(name = "refusal_reason", columnDefinition = "TEXT")
    private String refusalReason;

    @Column(name = "refusal_photo_url", columnDefinition = "TEXT")
    private String refusalPhotoUrl;

    @Column(name = "no_show_at")
    private LocalDateTime noShowAt;

    /** Arrivée à destination déclarée par le voyageur (UTC, V301). Nulle avant V301. */
    @Column(name = "arrived_at")
    private LocalDateTime arrivedAt;

    @Column(name = "payment_intent_id", length = 255)
    private String paymentIntentId;

    @Column(name = "awaiting_payment_expires_at")
    private LocalDateTime awaitingPaymentExpiresAt;

    /**
     * Instant où le bid est entré dans la file d'attente du voyageur, c'est-à-dire
     * où l'accord de négociation est devenu une demande en attente (repère d'entrée,
     * sans annulation automatique : une demande se ferme au départ du trajet).
     *
     * <p>{@code null} pour une demande ferme, qui naît PENDING : son horloge est
     * alors {@code createdAt}, et la requête les confond par un {@code COALESCE}.
     * Un accord de négociation, lui, entre dans cette file bien après sa création —
     * le fil ayant pu vivre jusqu'à 72 h — et doit donc repartir de l'accord, sinon
     * le cas nominal (fil de plus de 24 h) serait annulé au tick suivant.
     */
    @Column(name = "pending_since")
    private LocalDateTime pendingSince;

    /**
     * Passage à {@code CANCELLED} (UTC, V316), posé par {@link #setStatus}. Avec
     * {@link #cancelledFromStatus}, garde le contact ouvert 48 h après l'annulation d'une
     * commande en cours ({@link ContactWindow#isRecentlyCancelled}, FLUTTER-P1). Nul pour les
     * annulations antérieures à V316.
     */
    @Column(name = "cancelled_at")
    private LocalDateTime cancelledAt;

    /** Statut quitté au passage à {@code CANCELLED} (V316). Nul pour les annulations antérieures. */
    @Enumerated(EnumType.STRING)
    @Column(name = "cancelled_from_status", length = 30)
    private BidStatus cancelledFromStatus;

    /** Confirmation de livraison (V285). Borne la fenêtre d'appel audio : J+3. */
    @Column(name = "delivered_at")
    private LocalDateTime deliveredAt;

    @Column(name = "shipment_counted", nullable = false)
    private boolean shipmentCounted = false;

    @Enumerated(EnumType.STRING)
    @Column(name = "payment_method", nullable = false, length = 20)
    private PaymentMethod paymentMethod = PaymentMethod.STRIPE;

    /** MSISDN du payeur (chiffres seuls), chiffré ; V249 élargit la colonne et vide les valeurs legacy. */
    @jakarta.persistence.Convert(converter = com.yadony.api.common.EncryptedStringConverter.class)
    @Column(name = "mobile_money_phone", length = 255)
    private String mobileMoneyPhone;

    @Column(name = "mobile_money_country_code", length = 5)
    private String mobileMoneyCountryCode;

    @Column(name = "commission_payment_intent_id", length = 255)
    private String commissionPaymentIntentId;

    @Enumerated(EnumType.STRING)
    @Column(name = "commission_status", length = 20)
    private CommissionStatus commissionStatus;

    @Column(name = "commission_retry_count", nullable = false)
    private int commissionRetryCount = 0;

    @Enumerated(EnumType.STRING)
    @Column(name = "commission_charged_via", length = 10)
    private CommissionChargedVia commissionChargedVia;

    /** Taux de commission effectif figé à la création du paiement (snapshot). */
    /**
     * Commission espèces réellement prélevée au voyageur (portefeuille, carte, après 3DS), dans la devise du colis
     * (V348). Null avant le prélèvement, et pour les colis antérieurs à la colonne.
     */
    @Column(name = "cash_commission_charged_amount", precision = 14, scale = 2)
    private java.math.BigDecimal cashCommissionChargedAmount;

    @Column(name = "commission_rate", precision = 7, scale = 6)
    private java.math.BigDecimal commissionRate;

    /** Grille de commission figée à la création du bid (null : bid antérieur aux grilles, chemin hérité). */
    @Column(name = "commission_grid_id")
    private UUID commissionGridId;

    /** Taux spécial (voyageur/expéditeur) figé à la proposition de négociation ; null si aucun. */
    @Column(name = "commission_override_rate", precision = 7, scale = 6)
    private java.math.BigDecimal commissionOverrideRate;

    /** Facteur du bon de parrainage figé à la proposition de négociation ; null si aucun. */
    @Column(name = "commission_voucher_factor", precision = 4, scale = 3)
    private java.math.BigDecimal commissionVoucherFactor;

    /** Code promo brut entré par l'expéditeur à la création du bid (nullable). */
    @Column(name = "promo_code", length = 40)
    private String promoCode;

    /** FK vers promo_codes, figé au moment du paiement (nullable si pas de promo). */
    @Column(name = "promo_code_id")
    private java.util.UUID promoCodeId;

    @Enumerated(EnumType.STRING)
    @Column(name = "pricing_mode", nullable = false, length = 10)
    private BidPricingMode pricingMode = BidPricingMode.KG;

    /** Nature du colis (V430) : ordinaire, ou achat en ligne livré chez le voyageur. Tous les colis existants : STANDARD. */
    @Enumerated(EnumType.STRING)
    @org.hibernate.annotations.ColumnDefault("'STANDARD'")
    @Column(name = "parcel_kind", nullable = false, length = 16)
    private ParcelKind parcelKind = ParcelKind.STANDARD;

    /** Report du trajet auquel l'expéditeur n'a pas encore répondu (V278). Nul : rien à décider. */
    @Column(name = "pending_reschedule_id")
    private UUID pendingRescheduleId;

    /**
     * Moment où l'argent du colis part vers le transporteur (V383) : à la livraison tant que rien
     * n'est décidé, figé à l'acceptation par {@link PayoutTriggerPolicy#freeze}, jamais recalculé.
     * Aucun setter public : seule la règle l'écrit.
     */
    @Enumerated(EnumType.STRING)
    @org.hibernate.annotations.ColumnDefault("'DELIVERY'")
    @Column(name = "payout_trigger", nullable = false, length = 16)
    private PayoutTrigger payoutTrigger = PayoutTrigger.DELIVERY;

    /** Instant où {@link #payoutTrigger} a été figé (V383) ; nul tant que le colis n'a jamais été accepté. */
    @Column(name = "payout_trigger_frozen_at")
    private LocalDateTime payoutTriggerFrozenAt;

    public PayoutTrigger getPayoutTrigger() { return payoutTrigger; }
    public LocalDateTime getPayoutTriggerFrozenAt() { return payoutTriggerFrozenAt; }
    /** La règle a été figée par une acceptation (ou par V383 pour un colis déjà accepté avant elle). */
    public boolean isPayoutTriggerFrozen() { return payoutTriggerFrozenAt != null; }

    /** Réservé à {@link PayoutTriggerPolicy#freeze}, qui garantit l'écriture unique. */
    void freezePayoutTrigger(PayoutTrigger trigger, LocalDateTime at) {
        this.payoutTrigger = trigger;
        this.payoutTriggerFrozenAt = at;
    }

    public UUID getPendingRescheduleId() { return pendingRescheduleId; }
    public void setPendingRescheduleId(UUID pendingRescheduleId) { this.pendingRescheduleId = pendingRescheduleId; }

    public UUID getAnnouncementId() { return announcementId; }
    public void setAnnouncementId(UUID announcementId) { this.announcementId = announcementId; }

    public UUID getSenderId() { return senderId; }
    public void setSenderId(UUID senderId) { this.senderId = senderId; }

    public BigDecimal getWeightKg() { return weightKg; }
    public void setWeightKg(BigDecimal weightKg) { this.weightKg = weightKg; }
    public ItemSize getItemSize() { return itemSize; }
    public void setItemSize(ItemSize itemSize) { this.itemSize = itemSize; }
    public BigDecimal getVolumeM3() { return volumeM3; }
    public void setVolumeM3(BigDecimal volumeM3) { this.volumeM3 = volumeM3; }
    public BigDecimal getCapacityReservedKg() { return capacityReservedKg; }
    public void setCapacityReservedKg(BigDecimal capacityReservedKg) { this.capacityReservedKg = capacityReservedKg; }
    public BigDecimal getCapacityReservedVolumeM3() { return capacityReservedVolumeM3; }
    public void setCapacityReservedVolumeM3(BigDecimal capacityReservedVolumeM3) {
        this.capacityReservedVolumeM3 = capacityReservedVolumeM3;
    }

    public BigDecimal getNegotiatedNetEur() { return negotiatedNetEur; }
    public void setNegotiatedNetEur(BigDecimal negotiatedNetEur) { this.negotiatedNetEur = negotiatedNetEur; }
    public BigDecimal getNegotiatedGrossEur() { return negotiatedGrossEur; }
    public void setNegotiatedGrossEur(BigDecimal negotiatedGrossEur) { this.negotiatedGrossEur = negotiatedGrossEur; }
    public int getNegotiationRound() { return negotiationRound; }
    public void setNegotiationRound(int negotiationRound) { this.negotiationRound = negotiationRound; }
    public LocalDateTime getSenderLastReadAt() { return senderLastReadAt; }
    public void setSenderLastReadAt(LocalDateTime senderLastReadAt) { this.senderLastReadAt = senderLastReadAt; }
    public LocalDateTime getTravelerLastReadAt() { return travelerLastReadAt; }
    public void setTravelerLastReadAt(LocalDateTime travelerLastReadAt) { this.travelerLastReadAt = travelerLastReadAt; }

    // Rangement / retrait de la discussion : les setters ne touchent que l'objet en
    // mémoire (colonnes non modifiables par save()), la base s'écrit par BidRepository.
    public LocalDateTime getNegotiationSenderArchivedAt() { return negotiationSenderArchivedAt; }
    public void setNegotiationSenderArchivedAt(LocalDateTime at) { this.negotiationSenderArchivedAt = at; }
    public LocalDateTime getNegotiationTravelerArchivedAt() { return negotiationTravelerArchivedAt; }
    public void setNegotiationTravelerArchivedAt(LocalDateTime at) { this.negotiationTravelerArchivedAt = at; }
    public LocalDateTime getNegotiationSenderHiddenAt() { return negotiationSenderHiddenAt; }
    public void setNegotiationSenderHiddenAt(LocalDateTime at) { this.negotiationSenderHiddenAt = at; }
    public LocalDateTime getNegotiationTravelerHiddenAt() { return negotiationTravelerHiddenAt; }
    public void setNegotiationTravelerHiddenAt(LocalDateTime at) { this.negotiationTravelerHiddenAt = at; }

    /** Discussion rangée par le participant ({@code asTraveler} : voyageur du trajet, sinon expéditeur). */
    public boolean isNegotiationArchivedBy(boolean asTraveler) {
        return (asTraveler ? negotiationTravelerArchivedAt : negotiationSenderArchivedAt) != null;
    }

    /** Discussion retirée de la liste du participant. */
    public boolean isNegotiationHiddenBy(boolean asTraveler) {
        return (asTraveler ? negotiationTravelerHiddenAt : negotiationSenderHiddenAt) != null;
    }

    public UUID getLinkedNegotiationThreadId() { return linkedNegotiationThreadId; }
    public void setLinkedNegotiationThreadId(UUID id) { this.linkedNegotiationThreadId = id; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public String getContentCategory() { return contentCategory; }
    public void setContentCategory(String contentCategory) { this.contentCategory = contentCategory; }

    public String getRecipientName() { return recipientName; }
    public void setRecipientName(String recipientName) { this.recipientName = recipientName; }

    public String getRecipientPhone() { return recipientPhone; }
    public void setRecipientPhone(String recipientPhone) { this.recipientPhone = recipientPhone; }

    public UUID getRecipientUserId() { return recipientUserId; }
    public void setRecipientUserId(UUID recipientUserId) { this.recipientUserId = recipientUserId; }

    public BigDecimal getParcelValueAmount() { return parcelValueAmount; }
    public void setParcelValueAmount(BigDecimal parcelValueAmount) { this.parcelValueAmount = parcelValueAmount; }

    public String getParcelValueCurrency() { return parcelValueCurrency; }
    public void setParcelValueCurrency(String parcelValueCurrency) { this.parcelValueCurrency = parcelValueCurrency; }

    public BigDecimal getParcelValueEur() { return parcelValueEur; }
    public void setParcelValueEur(BigDecimal parcelValueEur) { this.parcelValueEur = parcelValueEur; }

    public LocalDateTime getCustomsRiskAcknowledgedAt() { return customsRiskAcknowledgedAt; }
    public void setCustomsRiskAcknowledgedAt(LocalDateTime customsRiskAcknowledgedAt) { this.customsRiskAcknowledgedAt = customsRiskAcknowledgedAt; }

    public LocalDateTime getDisclaimerSignedAt() { return disclaimerSignedAt; }
    public void setDisclaimerSignedAt(LocalDateTime disclaimerSignedAt) { this.disclaimerSignedAt = disclaimerSignedAt; }

    public String getDisclaimerSignedIp() { return disclaimerSignedIp; }
    public void setDisclaimerSignedIp(String disclaimerSignedIp) { this.disclaimerSignedIp = disclaimerSignedIp; }

    public BidStatus getStatus() { return status; }
    /**
     * Change le statut. Le premier passage à {@code CANCELLED} horodate l'annulation et retient
     * le statut quitté (V316) : tous les chemins d'annulation passent par ici, aucun par une
     * mise à jour JPQL en masse.
     */
    public void setStatus(BidStatus status) {
        if (status == BidStatus.CANCELLED && this.status != BidStatus.CANCELLED) {
            this.cancelledAt = LocalDateTime.now(java.time.ZoneOffset.UTC);
            this.cancelledFromStatus = this.status;
        }
        this.status = status;
    }

    public LocalDateTime getCancelledAt() { return cancelledAt; }
    public void setCancelledAt(LocalDateTime cancelledAt) { this.cancelledAt = cancelledAt; }

    public BidStatus getCancelledFromStatus() { return cancelledFromStatus; }
    public void setCancelledFromStatus(BidStatus cancelledFromStatus) { this.cancelledFromStatus = cancelledFromStatus; }

    public String getCurrency() { return currency; }
    public void setCurrency(String currency) { this.currency = currency; }

    public String getQrToken() { return qrToken; }
    public void setQrToken(String qrToken) { this.qrToken = qrToken; }

    public String getTrackingNumber() { return trackingNumber; }
    public void setTrackingNumber(String trackingNumber) { this.trackingNumber = trackingNumber; }

    public String getTrackingToken() { return trackingToken; }
    public void setTrackingToken(String trackingToken) { this.trackingToken = trackingToken; }

    public String getRejectionReason() { return rejectionReason; }
    public void setRejectionReason(String rejectionReason) { this.rejectionReason = rejectionReason; }

    public String getHandoverLocation() { return handoverLocation; }
    public void setHandoverLocation(String handoverLocation) { this.handoverLocation = handoverLocation; }

    public LocalDateTime getHandoverDeadline() { return handoverDeadline; }
    public void setHandoverDeadline(LocalDateTime handoverDeadline) { this.handoverDeadline = handoverDeadline; }

    /**
     * Copie la date limite de dépôt + le lieu de pickup du trajet sur le bid au
     * moment de l'acceptation. Le bid devient autoporteur : toute la logique
     * aval (no-show, alerte H-2, confirm-presence) lit ses propres champs.
     */
    public void applyHandoverFrom(AnnouncementEntity announcement) {
        this.handoverDeadline = announcement.getHandoverDeadline();
        // Colis achat en ligne : l'expéditeur ne remet rien au voyageur, l'achat arrive chez lui par le marchand.
        // L'adresse de remise du trajet ne concerne pas ce colis, la limite de dépôt seule est reprise.
        this.handoverLocation = parcelKind == ParcelKind.SHOPPING ? null : announcement.getPickupAddressLabel();
    }

    public boolean isVoyageurConfirmed() { return voyageurConfirmed; }
    public void setVoyageurConfirmed(boolean voyageurConfirmed) { this.voyageurConfirmed = voyageurConfirmed; }

    public String getConfirmationCode() { return confirmationCode; }
    public void setConfirmationCode(String confirmationCode) { this.confirmationCode = confirmationCode; }

    public LocalDateTime getConfirmationCodeExpiry() { return confirmationCodeExpiry; }
    public void setConfirmationCodeExpiry(LocalDateTime confirmationCodeExpiry) { this.confirmationCodeExpiry = confirmationCodeExpiry; }

    public int getConfirmationCodeAttempts() { return confirmationCodeAttempts; }
    public void setConfirmationCodeAttempts(int confirmationCodeAttempts) { this.confirmationCodeAttempts = confirmationCodeAttempts; }

    public int getConfirmationCodeRefreshCount() { return confirmationCodeRefreshCount; }
    public void setConfirmationCodeRefreshCount(int confirmationCodeRefreshCount) { this.confirmationCodeRefreshCount = confirmationCodeRefreshCount; }

    public LocalDateTime getConfirmationCodeRefreshWindowStart() { return confirmationCodeRefreshWindowStart; }
    public void setConfirmationCodeRefreshWindowStart(LocalDateTime confirmationCodeRefreshWindowStart) { this.confirmationCodeRefreshWindowStart = confirmationCodeRefreshWindowStart; }

    public boolean isConfirmationCodePublicEnabled() { return confirmationCodePublicEnabled; }
    public void setConfirmationCodePublicEnabled(boolean confirmationCodePublicEnabled) { this.confirmationCodePublicEnabled = confirmationCodePublicEnabled; }

    public String getReturnCode() { return returnCode; }
    public void setReturnCode(String returnCode) { this.returnCode = returnCode; }

    public LocalDateTime getReturnCodeExpiry() { return returnCodeExpiry; }
    public void setReturnCodeExpiry(LocalDateTime returnCodeExpiry) { this.returnCodeExpiry = returnCodeExpiry; }

    public int getReturnCodeAttempts() { return returnCodeAttempts; }
    public void setReturnCodeAttempts(int returnCodeAttempts) { this.returnCodeAttempts = returnCodeAttempts; }

    public LocalDateTime getReturnDeadline() { return returnDeadline; }
    public void setReturnDeadline(LocalDateTime returnDeadline) { this.returnDeadline = returnDeadline; }

    public LocalDateTime getReturnedAt() { return returnedAt; }
    public void setReturnedAt(LocalDateTime returnedAt) { this.returnedAt = returnedAt; }

    public LocalDateTime getReturnWarningSentAt() { return returnWarningSentAt; }
    public void setReturnWarningSentAt(LocalDateTime returnWarningSentAt) { this.returnWarningSentAt = returnWarningSentAt; }

    public LocalDateTime getReturnExpiredNotifiedAt() { return returnExpiredNotifiedAt; }
    public void setReturnExpiredNotifiedAt(LocalDateTime returnExpiredNotifiedAt) {
        this.returnExpiredNotifiedAt = returnExpiredNotifiedAt;
    }

    public LocalDateTime getH2AlertSentAt() { return h2AlertSentAt; }
    public void setH2AlertSentAt(LocalDateTime h2AlertSentAt) { this.h2AlertSentAt = h2AlertSentAt; }

    public boolean isDeletedBySender() { return deletedBySender; }
    public void setDeletedBySender(boolean deletedBySender) { this.deletedBySender = deletedBySender; }

    public boolean isDeletedByTraveler() { return deletedByTraveler; }
    public void setDeletedByTraveler(boolean deletedByTraveler) { this.deletedByTraveler = deletedByTraveler; }

    public String getRefusalReason() { return refusalReason; }
    public void setRefusalReason(String refusalReason) { this.refusalReason = refusalReason; }

    public String getRefusalPhotoUrl() { return refusalPhotoUrl; }
    public void setRefusalPhotoUrl(String refusalPhotoUrl) { this.refusalPhotoUrl = refusalPhotoUrl; }

    public LocalDateTime getNoShowAt() { return noShowAt; }
    public void setNoShowAt(LocalDateTime noShowAt) { this.noShowAt = noShowAt; }

    public LocalDateTime getArrivedAt() { return arrivedAt; }
    public void setArrivedAt(LocalDateTime arrivedAt) { this.arrivedAt = arrivedAt; }

    public String getPaymentIntentId() { return paymentIntentId; }
    public void setPaymentIntentId(String paymentIntentId) { this.paymentIntentId = paymentIntentId; }

    public LocalDateTime getAwaitingPaymentExpiresAt() { return awaitingPaymentExpiresAt; }
    public void setAwaitingPaymentExpiresAt(LocalDateTime awaitingPaymentExpiresAt) { this.awaitingPaymentExpiresAt = awaitingPaymentExpiresAt; }

    public LocalDateTime getPendingSince() { return pendingSince; }
    public void setPendingSince(LocalDateTime pendingSince) { this.pendingSince = pendingSince; }

    public LocalDateTime getDeliveredAt() { return deliveredAt; }

    /** Première confirmation seulement : une relivraison ne repousse pas la fenêtre. */
    public void markDelivered(LocalDateTime at) {
        if (this.deliveredAt == null) this.deliveredAt = at;
    }

    public boolean isShipmentCounted() { return shipmentCounted; }
    public void setShipmentCounted(boolean shipmentCounted) { this.shipmentCounted = shipmentCounted; }

    public PaymentMethod getPaymentMethod() { return paymentMethod; }
    public void setPaymentMethod(PaymentMethod paymentMethod) { this.paymentMethod = paymentMethod; }

    public String getCommissionPaymentIntentId() { return commissionPaymentIntentId; }
    public void setCommissionPaymentIntentId(String commissionPaymentIntentId) { this.commissionPaymentIntentId = commissionPaymentIntentId; }

    public CommissionStatus getCommissionStatus() { return commissionStatus; }
    public void setCommissionStatus(CommissionStatus commissionStatus) { this.commissionStatus = commissionStatus; }

    public int getCommissionRetryCount() { return commissionRetryCount; }
    public void setCommissionRetryCount(int commissionRetryCount) { this.commissionRetryCount = commissionRetryCount; }

    public CommissionChargedVia getCommissionChargedVia() { return commissionChargedVia; }
    public void setCommissionChargedVia(CommissionChargedVia commissionChargedVia) { this.commissionChargedVia = commissionChargedVia; }

    public java.math.BigDecimal getCommissionRate() { return commissionRate; }
    public void setCommissionRate(java.math.BigDecimal commissionRate) { this.commissionRate = commissionRate; }

    public UUID getCommissionGridId() { return commissionGridId; }
    public void setCommissionGridId(UUID commissionGridId) { this.commissionGridId = commissionGridId; }

    public java.math.BigDecimal getCommissionOverrideRate() { return commissionOverrideRate; }
    public void setCommissionOverrideRate(java.math.BigDecimal commissionOverrideRate) { this.commissionOverrideRate = commissionOverrideRate; }

    public java.math.BigDecimal getCashCommissionChargedAmount() { return cashCommissionChargedAmount; }
    public void setCashCommissionChargedAmount(java.math.BigDecimal cashCommissionChargedAmount) { this.cashCommissionChargedAmount = cashCommissionChargedAmount; }

    public java.math.BigDecimal getCommissionVoucherFactor() { return commissionVoucherFactor; }
    public void setCommissionVoucherFactor(java.math.BigDecimal commissionVoucherFactor) { this.commissionVoucherFactor = commissionVoucherFactor; }

    public String getPromoCode() { return promoCode; }
    public void setPromoCode(String promoCode) { this.promoCode = promoCode != null ? promoCode.toUpperCase() : null; }

    public java.util.UUID getPromoCodeId() { return promoCodeId; }
    public void setPromoCodeId(java.util.UUID promoCodeId) { this.promoCodeId = promoCodeId; }

    public BidPricingMode getPricingMode() { return pricingMode; }
    public void setPricingMode(BidPricingMode pricingMode) { this.pricingMode = pricingMode; }

    public ParcelKind getParcelKind() { return parcelKind; }
    public void setParcelKind(ParcelKind parcelKind) { this.parcelKind = parcelKind; }

    public String getMobileMoneyPhone() { return mobileMoneyPhone; }
    public void setMobileMoneyPhone(String mobileMoneyPhone) { this.mobileMoneyPhone = mobileMoneyPhone; }

    public String getMobileMoneyCountryCode() { return mobileMoneyCountryCode; }
    public void setMobileMoneyCountryCode(String mobileMoneyCountryCode) { this.mobileMoneyCountryCode = mobileMoneyCountryCode; }

    public boolean isDeliveryCounted() { return deliveryCounted; }
    public void setDeliveryCounted(boolean deliveryCounted) { this.deliveryCounted = deliveryCounted; }
}
