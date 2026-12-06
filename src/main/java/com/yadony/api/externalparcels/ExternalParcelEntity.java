package com.yadony.api.externalparcels;

import com.yadony.api.common.BaseEntity;
import com.yadony.api.common.EncryptedStringConverter;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import org.hibernate.annotations.Where;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Colis hors Yadony : confié à un voyageur d'un trajet sans passer par une offre. Les noms et téléphones des deux
 * parties sont chiffrés ; les {@code *PhoneKey} (HMAC du numéro en chiffres seuls) servent à rattacher le colis à un
 * compte sans déchiffrer. Le jeton public n'est conservé chiffré que pour pouvoir repartager le lien ; la recherche
 * passe par son empreinte. L'anonymisation ({@link #anonymize}) efface noms, téléphones, clés, jeton chiffré et photo :
 * ils sont donc nullables en base (V424) ; seuls le numéro de suivi, l'empreinte du jeton, les étapes et l'audit restent.
 */
@Entity
@Table(name = "external_parcels")
@Where(clause = "deleted_at IS NULL")
public class ExternalParcelEntity extends BaseEntity {

    @Column(name = "announcement_id", nullable = false, updatable = false)
    private UUID announcementId;

    @Column(name = "created_by", nullable = false, updatable = false)
    private UUID createdBy;

    /**
     * Créateur du trajet, recopié à la création (V425) : la liste « à confirmer » lit les questions dues d'un compte
     * directement, sans parcourir celles des autres. Le créateur d'un trajet ne change jamais.
     */
    @Column(name = "trip_creator_id", nullable = false, updatable = false)
    private UUID tripCreatorId;

    @Column(name = "tracking_number", nullable = false, length = 12, updatable = false)
    private String trackingNumber;

    @Convert(converter = EncryptedStringConverter.class)
    @Column(name = "public_token_enc", columnDefinition = "TEXT")
    private String publicToken;

    /** SHA-256 du jeton public en hexadécimal minuscule. */
    @Column(name = "public_token_hash", nullable = false, length = 64, unique = true, updatable = false)
    private String publicTokenHash;

    @Column(name = "photo_key", length = 500)
    private String photoKey;

    @Column(name = "weight_kg", nullable = false, precision = 6, scale = 2)
    private BigDecimal weightKg;

    @Column(name = "content_category", nullable = false, length = 40)
    private String contentCategory;

    @Convert(converter = EncryptedStringConverter.class)
    @Column(name = "sender_name_enc", columnDefinition = "TEXT")
    private String senderName;

    @Convert(converter = EncryptedStringConverter.class)
    @Column(name = "sender_phone_enc", columnDefinition = "TEXT")
    private String senderPhone;

    @Column(name = "sender_phone_key", length = 64)
    private String senderPhoneKey;

    @Convert(converter = EncryptedStringConverter.class)
    @Column(name = "recipient_name_enc", columnDefinition = "TEXT")
    private String recipientName;

    @Convert(converter = EncryptedStringConverter.class)
    @Column(name = "recipient_phone_enc", columnDefinition = "TEXT")
    private String recipientPhone;

    @Column(name = "recipient_phone_key", length = 64)
    private String recipientPhoneKey;

    @Column(name = "sender_user_id")
    private UUID senderUserId;

    @Column(name = "recipient_user_id")
    private UUID recipientUserId;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 24)
    private ExternalParcelStatus status = ExternalParcelStatus.AT_DEPARTURE_STORE;

    @Column(name = "arrived_at")
    private LocalDateTime arrivedAt;

    @Column(name = "delivered_at")
    private LocalDateTime deliveredAt;

    @Column(name = "delivery_question_due_at")
    private LocalDateTime deliveryQuestionDueAt;

    /** Dernier push de la question de livraison ; inférieur à l'échéance (ou nul) : une relance est à envoyer. */
    @Column(name = "delivery_question_notified_at")
    private LocalDateTime deliveryQuestionNotifiedAt;

    @Column(name = "anonymized_at")
    private LocalDateTime anonymizedAt;

    protected ExternalParcelEntity() {
        // Hibernate
    }

    public ExternalParcelEntity(UUID announcementId, UUID createdBy, UUID tripCreatorId, String trackingNumber,
                                String publicToken, String publicTokenHash, String photoKey, BigDecimal weightKg,
                                String contentCategory) {
        this.announcementId = announcementId;
        this.createdBy = createdBy;
        this.tripCreatorId = tripCreatorId;
        this.trackingNumber = trackingNumber;
        this.publicToken = publicToken;
        this.publicTokenHash = publicTokenHash;
        this.photoKey = photoKey;
        this.weightKg = weightKg;
        this.contentCategory = contentCategory;
    }

    public UUID getAnnouncementId() { return announcementId; }

    public UUID getCreatedBy() { return createdBy; }

    public UUID getTripCreatorId() { return tripCreatorId; }

    public String getTrackingNumber() { return trackingNumber; }

    public String getPublicToken() { return publicToken; }

    public String getPublicTokenHash() { return publicTokenHash; }

    public String getPhotoKey() { return photoKey; }

    public void setPhotoKey(String photoKey) { this.photoKey = photoKey; }

    public BigDecimal getWeightKg() { return weightKg; }

    public String getContentCategory() { return contentCategory; }

    public String getSenderName() { return senderName; }

    public String getSenderPhone() { return senderPhone; }

    public String getSenderPhoneKey() { return senderPhoneKey; }

    public String getRecipientName() { return recipientName; }

    public String getRecipientPhone() { return recipientPhone; }

    public String getRecipientPhoneKey() { return recipientPhoneKey; }

    public UUID getSenderUserId() { return senderUserId; }

    public void setSenderUserId(UUID senderUserId) { this.senderUserId = senderUserId; }

    public UUID getRecipientUserId() { return recipientUserId; }

    public void setRecipientUserId(UUID recipientUserId) { this.recipientUserId = recipientUserId; }

    public ExternalParcelStatus getStatus() { return status; }

    public void setStatus(ExternalParcelStatus status) { this.status = status; }

    public LocalDateTime getArrivedAt() { return arrivedAt; }

    public void setArrivedAt(LocalDateTime arrivedAt) { this.arrivedAt = arrivedAt; }

    public LocalDateTime getDeliveredAt() { return deliveredAt; }

    public void setDeliveredAt(LocalDateTime deliveredAt) { this.deliveredAt = deliveredAt; }

    public LocalDateTime getDeliveryQuestionDueAt() { return deliveryQuestionDueAt; }

    public void setDeliveryQuestionDueAt(LocalDateTime deliveryQuestionDueAt) {
        this.deliveryQuestionDueAt = deliveryQuestionDueAt;
    }

    public LocalDateTime getDeliveryQuestionNotifiedAt() { return deliveryQuestionNotifiedAt; }

    public void setDeliveryQuestionNotifiedAt(LocalDateTime deliveryQuestionNotifiedAt) {
        this.deliveryQuestionNotifiedAt = deliveryQuestionNotifiedAt;
    }

    public LocalDateTime getAnonymizedAt() { return anonymizedAt; }

    public void setAnonymizedAt(LocalDateTime anonymizedAt) { this.anonymizedAt = anonymizedAt; }

    /**
     * Efface les données personnelles du colis (rétention écoulée) et le marque anonymisé : noms, téléphones et clés de
     * rattachement des deux côtés, comptes rattachés, jeton chiffré (l'empreinte reste : la page répond 410) et clé de
     * la photo (la suppression de l'objet est faite par l'appelant). Numéro de suivi, poids, catégorie et étapes restent.
     */
    public void anonymize(LocalDateTime at) {
        setSender(null, null, null);
        setRecipient(null, null, null);
        this.senderUserId = null;
        this.recipientUserId = null;
        this.publicToken = null;
        this.photoKey = null;
        this.anonymizedAt = at;
    }

    /** Expéditeur : nom, téléphone chiffré et clé de rattachement (nuls si non renseignés). */
    public void setSender(String name, String phone, String phoneKey) {
        this.senderName = name;
        this.senderPhone = phone;
        this.senderPhoneKey = phoneKey;
    }

    /** Destinataire : nom, téléphone chiffré et clé de rattachement (nuls si non renseignés). */
    public void setRecipient(String name, String phone, String phoneKey) {
        this.recipientName = name;
        this.recipientPhone = phone;
        this.recipientPhoneKey = phoneKey;
    }
}
