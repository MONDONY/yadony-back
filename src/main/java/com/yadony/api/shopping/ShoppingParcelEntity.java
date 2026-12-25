package com.yadony.api.shopping;

import com.yadony.api.common.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import org.hibernate.annotations.Where;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Colis d'achat en ligne : une ligne par offre {@code SHOPPING} (V430). Porte le marchand, la preuve du panier (lien ou
 * capture, V433), l'adresse de réception chez le voyageur (révélée à l'expéditeur une fois le colis accepté,
 * {@code addressRevealedAt}), la réception (poids, photos, conformité), le report et les rappels. Les clés de photos
 * sont séparées par des virgules.
 */
@Entity
@Table(name = "shopping_parcels")
@Where(clause = "deleted_at IS NULL")
public class ShoppingParcelEntity extends BaseEntity {

    @Column(name = "bid_id", nullable = false, updatable = false)
    private UUID bidId;

    @Enumerated(EnumType.STRING)
    @Column(name = "state", nullable = false, length = 24)
    private ShoppingParcelState state = ShoppingParcelState.AWAITING_CONSENT;

    @Column(name = "merchant_name", nullable = false, length = 80)
    private String merchantName;

    @Column(name = "expected_delivery_date", nullable = false)
    private LocalDate expectedDeliveryDate;

    @org.hibernate.annotations.ColumnDefault("0")
    @Column(name = "deferral_count", nullable = false)
    private int deferralCount = 0;

    @Column(name = "merchant_code", length = 40)
    private String merchantCode;

    @Column(name = "reception_label", length = 80)
    private String receptionLabel;

    @Column(name = "reception_street", length = 200)
    private String receptionStreet;

    @Column(name = "reception_extra", length = 200)
    private String receptionExtra;

    @Column(name = "reception_postal_code", length = 20)
    private String receptionPostalCode;

    @Column(name = "reception_city", length = 120)
    private String receptionCity;

    @Column(name = "reception_country", length = 2)
    private String receptionCountry;

    @Column(name = "reception_recipient_name", length = 120)
    private String receptionRecipientName;

    /** Numéro que le livreur du marchand appelle, choisi par le voyageur (E.164) ; null s'il n'en donne pas. */
    @Column(name = "reception_phone", length = 16)
    private String receptionPhone;

    @Column(name = "consent_at")
    private LocalDateTime consentAt;

    @Column(name = "address_revealed_at")
    private LocalDateTime addressRevealedAt;

    @Column(name = "received_at")
    private LocalDateTime receivedAt;

    @Column(name = "received_weight_kg", precision = 6, scale = 2)
    private BigDecimal receivedWeightKg;

    @Column(name = "received_photo_keys", columnDefinition = "TEXT")
    private String receivedPhotoKeys;

    @Column(name = "received_conform")
    private Boolean receivedConform;

    @Column(name = "problem_reason", length = 32)
    private String problemReason;

    @Column(name = "problem_comment", length = 500)
    private String problemComment;

    @Column(name = "deferred_at")
    private LocalDateTime deferredAt;

    @Column(name = "origin_announcement_id")
    private UUID originAnnouncementId;

    /** Le client a choisi d'attendre le prochain voyage du même voyageur (V449) ; remis à zéro à chaque déplacement. */
    @Column(name = "wait_next_trip_at")
    private LocalDateTime waitNextTripAt;

    @Column(name = "reminder_d2_sent_at")
    private LocalDateTime reminderD2SentAt;

    @Column(name = "reminder_d1_sent_at")
    private LocalDateTime reminderD1SentAt;

    /** Relance de première réponse déjà partie (V448), posée par UPDATE conditionnel seulement. */
    @Column(name = "reply_overdue_notified_at", updatable = false)
    private LocalDateTime replyOverdueNotifiedAt;

    @Column(name = "stray_arrival_at")
    private LocalDateTime strayArrivalAt;

    @Column(name = "stray_photo_keys", columnDefinition = "TEXT")
    private String strayPhotoKeys;

    @Column(name = "stray_comment", length = 500)
    private String strayComment;

    @Column(name = "photos_purged_at")
    private LocalDateTime photosPurgedAt;

    @Column(name = "stray_photos_purged_at")
    private LocalDateTime strayPhotosPurgedAt;

    /** Lien du panier chez le marchand (HTTPS), joint à la demande pour le voyageur. */
    @Column(name = "cart_url", length = 500)
    private String cartUrl;

    /** Clé R2 de la capture du panier, sous {@code bids/{senderId}/}. */
    @Column(name = "cart_capture_key", length = 300)
    private String cartCaptureKey;

    @Column(name = "cart_capture_purged_at")
    private LocalDateTime cartCapturePurgedAt;

    /**
     * Qui passe la commande chez le marchand (V437) : {@link #PURCHASER_SENDER}, seul mode construit ; {@code TRAVELER}
     * est réservé (contrainte de la base, refusé par l'API).
     */
    @Column(name = "purchaser", nullable = false, length = 16)
    private String purchaser = PURCHASER_SENDER;

    public static final String PURCHASER_SENDER = "SENDER";

    protected ShoppingParcelEntity() {
    }

    public ShoppingParcelEntity(UUID bidId, String merchantName, LocalDate expectedDeliveryDate) {
        this.bidId = bidId;
        this.merchantName = merchantName;
        this.expectedDeliveryDate = expectedDeliveryDate;
    }

    public UUID getBidId() { return bidId; }

    /**
     * Le voyageur a-t-il confirmé une réception conforme ({@code received_at} posé et {@code received_conform} vrai) ?
     * Vrai quel que soit l'état de la fiche (reçu, reçu après report, close) ; faux tant que rien n'est reçu ou après
     * un problème signalé. Seule définition de « reçu conforme » : la réception, l'annulation par l'expéditeur
     * ({@code ShoppingGate#isReceivedConform}) et la vue la lisent toutes ici.
     */
    public boolean isReceivedConform() {
        return receivedAt != null && Boolean.TRUE.equals(receivedConform);
    }

    /**
     * La dernière réception déclarée est-elle non conforme (problème signalé : {@code received_at} posé et
     * {@code received_conform} faux) ? Seule condition du refus d'un achat en ligne par le voyageur.
     */
    public boolean isProblemReported() {
        return receivedAt != null && Boolean.FALSE.equals(receivedConform);
    }

    public ShoppingParcelState getState() { return state; }
    public void setState(ShoppingParcelState state) { this.state = state; }

    public String getMerchantName() { return merchantName; }
    public void setMerchantName(String merchantName) { this.merchantName = merchantName; }

    public LocalDate getExpectedDeliveryDate() { return expectedDeliveryDate; }
    public void setExpectedDeliveryDate(LocalDate expectedDeliveryDate) { this.expectedDeliveryDate = expectedDeliveryDate; }

    public int getDeferralCount() { return deferralCount; }
    public void setDeferralCount(int deferralCount) { this.deferralCount = deferralCount; }

    public String getMerchantCode() { return merchantCode; }
    public void setMerchantCode(String merchantCode) { this.merchantCode = merchantCode; }

    public String getPurchaser() { return purchaser; }
    public void setPurchaser(String purchaser) { this.purchaser = purchaser; }

    public String getReceptionLabel() { return receptionLabel; }
    public void setReceptionLabel(String receptionLabel) { this.receptionLabel = receptionLabel; }

    public String getReceptionStreet() { return receptionStreet; }
    public void setReceptionStreet(String receptionStreet) { this.receptionStreet = receptionStreet; }

    public String getReceptionExtra() { return receptionExtra; }
    public void setReceptionExtra(String receptionExtra) { this.receptionExtra = receptionExtra; }

    public String getReceptionPostalCode() { return receptionPostalCode; }
    public void setReceptionPostalCode(String receptionPostalCode) { this.receptionPostalCode = receptionPostalCode; }

    public String getReceptionCity() { return receptionCity; }
    public void setReceptionCity(String receptionCity) { this.receptionCity = receptionCity; }

    public String getReceptionCountry() { return receptionCountry; }
    public void setReceptionCountry(String receptionCountry) { this.receptionCountry = receptionCountry; }

    public String getReceptionRecipientName() { return receptionRecipientName; }
    public void setReceptionRecipientName(String receptionRecipientName) { this.receptionRecipientName = receptionRecipientName; }

    public String getReceptionPhone() { return receptionPhone; }
    public void setReceptionPhone(String receptionPhone) { this.receptionPhone = receptionPhone; }

    public LocalDateTime getConsentAt() { return consentAt; }
    public void setConsentAt(LocalDateTime consentAt) { this.consentAt = consentAt; }

    public LocalDateTime getAddressRevealedAt() { return addressRevealedAt; }
    public void setAddressRevealedAt(LocalDateTime addressRevealedAt) { this.addressRevealedAt = addressRevealedAt; }

    public LocalDateTime getReceivedAt() { return receivedAt; }
    public void setReceivedAt(LocalDateTime receivedAt) { this.receivedAt = receivedAt; }

    public BigDecimal getReceivedWeightKg() { return receivedWeightKg; }
    public void setReceivedWeightKg(BigDecimal receivedWeightKg) { this.receivedWeightKg = receivedWeightKg; }

    public String getReceivedPhotoKeys() { return receivedPhotoKeys; }
    public void setReceivedPhotoKeys(String receivedPhotoKeys) { this.receivedPhotoKeys = receivedPhotoKeys; }

    public Boolean getReceivedConform() { return receivedConform; }
    public void setReceivedConform(Boolean receivedConform) { this.receivedConform = receivedConform; }

    public String getProblemReason() { return problemReason; }
    public void setProblemReason(String problemReason) { this.problemReason = problemReason; }

    public String getProblemComment() { return problemComment; }
    public void setProblemComment(String problemComment) { this.problemComment = problemComment; }

    public LocalDateTime getDeferredAt() { return deferredAt; }
    public void setDeferredAt(LocalDateTime deferredAt) { this.deferredAt = deferredAt; }

    public UUID getOriginAnnouncementId() { return originAnnouncementId; }
    public void setOriginAnnouncementId(UUID originAnnouncementId) { this.originAnnouncementId = originAnnouncementId; }

    public LocalDateTime getWaitNextTripAt() { return waitNextTripAt; }
    public void setWaitNextTripAt(LocalDateTime waitNextTripAt) { this.waitNextTripAt = waitNextTripAt; }

    public LocalDateTime getReminderD2SentAt() { return reminderD2SentAt; }
    public void setReminderD2SentAt(LocalDateTime reminderD2SentAt) { this.reminderD2SentAt = reminderD2SentAt; }

    public LocalDateTime getReminderD1SentAt() { return reminderD1SentAt; }
    public void setReminderD1SentAt(LocalDateTime reminderD1SentAt) { this.reminderD1SentAt = reminderD1SentAt; }

    public LocalDateTime getStrayArrivalAt() { return strayArrivalAt; }
    public void setStrayArrivalAt(LocalDateTime strayArrivalAt) { this.strayArrivalAt = strayArrivalAt; }

    public String getStrayPhotoKeys() { return strayPhotoKeys; }
    public void setStrayPhotoKeys(String strayPhotoKeys) { this.strayPhotoKeys = strayPhotoKeys; }

    public String getStrayComment() { return strayComment; }
    public void setStrayComment(String strayComment) { this.strayComment = strayComment; }

    public LocalDateTime getPhotosPurgedAt() { return photosPurgedAt; }
    public void setPhotosPurgedAt(LocalDateTime photosPurgedAt) { this.photosPurgedAt = photosPurgedAt; }

    public LocalDateTime getStrayPhotosPurgedAt() { return strayPhotosPurgedAt; }
    public void setStrayPhotosPurgedAt(LocalDateTime strayPhotosPurgedAt) { this.strayPhotosPurgedAt = strayPhotosPurgedAt; }

    public String getCartUrl() { return cartUrl; }
    public void setCartUrl(String cartUrl) { this.cartUrl = cartUrl; }

    public String getCartCaptureKey() { return cartCaptureKey; }
    public void setCartCaptureKey(String cartCaptureKey) { this.cartCaptureKey = cartCaptureKey; }

    public LocalDateTime getCartCapturePurgedAt() { return cartCapturePurgedAt; }
    public void setCartCapturePurgedAt(LocalDateTime cartCapturePurgedAt) { this.cartCapturePurgedAt = cartCapturePurgedAt; }
}
