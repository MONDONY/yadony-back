package com.yadony.api.requests.entity;

import com.yadony.api.common.BaseEntity;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.payments.cash.PaymentMethodSetConverter;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import org.hibernate.annotations.SQLRestriction;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;

@Entity
@Table(name = "package_requests")
@SQLRestriction("deleted_at IS NULL")
public class PackageRequestEntity extends BaseEntity {

    @Column(name = "sender_id", nullable = false)
    private UUID senderId;

    @Column(name = "departure_city", nullable = false, length = 100)
    private String departureCity;

    @Column(name = "arrival_city", nullable = false, length = 100)
    private String arrivalCity;

    /** Pays ISO-2 choisi avec la ville (V452) ; null = inconnu, déduit du nom à la lecture. */
    @Column(name = "departure_country_code", length = 2)
    private String departureCountryCode;

    @Column(name = "arrival_country_code", length = 2)
    private String arrivalCountryCode;

    @Column(name = "desired_date")
    private LocalDate desiredDate;

    @Column(name = "date_tolerance_days")
    private Short dateToleranceDays;

    @Column(name = "weight_kg", nullable = false, precision = 8, scale = 2)
    private BigDecimal weightKg;

    @Enumerated(EnumType.STRING)
    @Column(name = "parcel_size", nullable = false, length = 10)
    private ParcelSize parcelSize;

    @Enumerated(EnumType.STRING)
    @Column(name = "transport_mode", length = 20)
    private com.yadony.api.matching.TransportMode transportMode;

    /** Taille du colis S à XL (V381). Null = non renseignée (anciennes apps, avion, bateau). */
    @Enumerated(EnumType.STRING)
    @Column(name = "item_size", length = 2)
    private com.yadony.api.matching.ItemSize itemSize;

    /** Dimensions du colis en cm (V382, bateau) : toutes renseignées ou toutes nulles. */
    @Column(name = "length_cm")
    private Integer lengthCm;

    @Column(name = "width_cm")
    private Integer widthCm;

    @Column(name = "height_cm")
    private Integer heightCm;

    /** Volume du colis en m³ (V382, bateau). Null hors bateau. */
    @Column(name = "volume_m3", precision = 8, scale = 3)
    private BigDecimal volumeM3;

    // Colonne élargie en TEXT par V171 (multi-sélection canonique jointe par virgule
    // peut dépasser 255) — columnDefinition reflète le vrai type DB (length est
    // trompeur : Hibernate ne le valide pas au runtime, mais un DDL futur s'y fierait).
    @Column(name = "content_category", nullable = false, columnDefinition = "TEXT")
    private String contentCategory;

    @Column(name = "description", length = 500)
    private String description;

    @Column(name = "target_price_eur", precision = 10, scale = 2)
    private BigDecimal targetPriceEur;

    /**
     * Code promo saisi par l'expéditeur à la création/publication (brut,
     * non validé ici — validation paresseuse au moment du paiement réel,
     * même contrat que {@code BidEntity.promoCode}). Copié sur le thread de
     * négociation dès sa création ({@code NegotiationService.start}) pour
     * être appliqué automatiquement au paiement, sans re-saisie.
     */
    @Column(name = "promo_code", length = 50)
    private String promoCode;

    /** Grille de commission figée à la création de la demande ; les fils en héritent (null : chemin hérité). */
    @Column(name = "commission_grid_id")
    private UUID commissionGridId;

    @Column(name = "photo_url", length = 500)
    private String photoUrl;

    @Column(name = "pickup_neighborhood", length = 100)
    private String pickupNeighborhood;

    @Column(name = "delivery_neighborhood", length = 100)
    private String deliveryNeighborhood;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private PackageRequestStatus status;

    /** Statut d'avant un retrait par la modération (V267), restitué par la restauration. */
    @Enumerated(EnumType.STRING)
    @Column(name = "status_before_removal", length = 20)
    private PackageRequestStatus statusBeforeRemoval;

    @Column(name = "currency", nullable = false, length = 3)
    private String currency = "EUR";

    @Column(name = "negotiable", nullable = false)
    private boolean negotiable = true;

    @Convert(converter = PaymentMethodSetConverter.class)
    @Column(name = "accepted_payment_methods", nullable = false)
    private Set<PaymentMethod> acceptedPaymentMethods = EnumSet.of(PaymentMethod.STRIPE);

    // Post-acceptation fields (nullable until accepted)
    @Column(name = "pickup_address_label", length = 255)
    private String pickupAddressLabel;

    @Column(name = "pickup_lat", precision = 9, scale = 6)
    private BigDecimal pickupLat;

    @Column(name = "pickup_lng", precision = 9, scale = 6)
    private BigDecimal pickupLng;

    @Column(name = "delivery_address_label", length = 255)
    private String deliveryAddressLabel;

    @Column(name = "delivery_lat", precision = 9, scale = 6)
    private BigDecimal deliveryLat;

    @Column(name = "delivery_lng", precision = 9, scale = 6)
    private BigDecimal deliveryLng;

    @Column(name = "recipient_name", length = 100)
    private String recipientName;

    @Column(name = "recipient_phone", length = 30)
    private String recipientPhone;

    @Column(name = "recipient_city", length = 100)
    private String recipientCity;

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

    /**
     * Consultations du détail par un voyageur connecté (propriétaire exclu). Nullable
     * à dessein (piège H2, voir V261) ; l'écriture passe uniquement par
     * {@link com.yadony.api.requests.repository.PackageRequestRepository#incrementViewCount}.
     * {@code updatable = false} : un save de l'entité (ex. modification d'un autre champ
     * sur une instance chargée avant l'incrément) ne doit jamais réécrire une valeur
     * périmée par-dessus le compteur incrémenté en base par l'UPDATE JPQL ci-dessus.
     */
    @Column(name = "view_count", updatable = false)
    private Long viewCount = 0L;

    // === NO-ARG CONSTRUCTOR (required by JPA) ===

    public PackageRequestEntity() { /* JPA */ }

    // === GETTERS ===

    public UUID getSenderId() { return senderId; }

    public String getDepartureCity() { return departureCity; }

    public String getArrivalCity() { return arrivalCity; }
    public String getDepartureCountryCode() { return departureCountryCode; }
    public String getArrivalCountryCode() { return arrivalCountryCode; }

    public LocalDate getDesiredDate() { return desiredDate; }

    public Short getDateToleranceDays() { return dateToleranceDays; }

    public BigDecimal getWeightKg() { return weightKg; }

    public ParcelSize getParcelSize() { return parcelSize; }

    public com.yadony.api.matching.TransportMode getTransportMode() { return transportMode; }

    public String getContentCategory() { return contentCategory; }

    public String getDescription() { return description; }

    public BigDecimal getTargetPriceEur() { return targetPriceEur; }
    public String getPromoCode() { return promoCode; }

    public String getPhotoUrl() { return photoUrl; }

    public String getPickupNeighborhood() { return pickupNeighborhood; }

    public String getDeliveryNeighborhood() { return deliveryNeighborhood; }

    public PackageRequestStatus getStatus() { return status; }

    /**
     * Une demande encore réellement ouverte à une proposition de trajet : listable en
     * recherche, consultable par n'importe quel voyageur, publiable sur la page publique
     * de partage. Même rôle que {@code AnnouncementEntity#isPubliclyListable()} côté
     * trajet ; source unique pour ne pas laisser diverger les multiples copies locales de
     * {@code OPEN}/{@code NEGOTIATING} qui existaient (recherche, détail, invitation,
     * page publique de partage).
     */
    public boolean isPubliclyListable() {
        return status == PackageRequestStatus.OPEN || status == PackageRequestStatus.NEGOTIATING;
    }

    public PackageRequestStatus getStatusBeforeRemoval() { return statusBeforeRemoval; }

    public String getCurrency() { return currency; }

    public boolean isNegotiable() { return negotiable; }

    public Set<PaymentMethod> getAcceptedPaymentMethods() { return acceptedPaymentMethods; }

    public String getPickupAddressLabel() { return pickupAddressLabel; }

    public BigDecimal getPickupLat() { return pickupLat; }

    public BigDecimal getPickupLng() { return pickupLng; }

    public String getDeliveryAddressLabel() { return deliveryAddressLabel; }

    public BigDecimal getDeliveryLat() { return deliveryLat; }

    public BigDecimal getDeliveryLng() { return deliveryLng; }

    public String getRecipientName() { return recipientName; }

    public String getRecipientPhone() { return recipientPhone; }

    public String getRecipientCity() { return recipientCity; }

    public BigDecimal getParcelValueAmount() { return parcelValueAmount; }
    public void setParcelValueAmount(BigDecimal parcelValueAmount) { this.parcelValueAmount = parcelValueAmount; }

    public String getParcelValueCurrency() { return parcelValueCurrency; }
    public void setParcelValueCurrency(String parcelValueCurrency) { this.parcelValueCurrency = parcelValueCurrency; }

    public BigDecimal getParcelValueEur() { return parcelValueEur; }
    public void setParcelValueEur(BigDecimal parcelValueEur) { this.parcelValueEur = parcelValueEur; }

    public LocalDateTime getCustomsRiskAcknowledgedAt() { return customsRiskAcknowledgedAt; }
    public void setCustomsRiskAcknowledgedAt(LocalDateTime customsRiskAcknowledgedAt) { this.customsRiskAcknowledgedAt = customsRiskAcknowledgedAt; }

    public LocalDateTime getDisclaimerSignedAt() { return disclaimerSignedAt; }

    public String getDisclaimerSignedIp() { return disclaimerSignedIp; }

    public long getViewCount() { return viewCount == null ? 0L : viewCount; }

    // === SETTERS ===

    public void setSenderId(UUID senderId) { this.senderId = senderId; }

    public void setDepartureCity(String departureCity) { this.departureCity = departureCity; }

    public void setArrivalCity(String arrivalCity) { this.arrivalCity = arrivalCity; }
    public void setDepartureCountryCode(String departureCountryCode) { this.departureCountryCode = departureCountryCode; }
    public void setArrivalCountryCode(String arrivalCountryCode) { this.arrivalCountryCode = arrivalCountryCode; }

    public void setDesiredDate(LocalDate desiredDate) { this.desiredDate = desiredDate; }

    public void setDateToleranceDays(Short dateToleranceDays) { this.dateToleranceDays = dateToleranceDays; }

    public void setWeightKg(BigDecimal weightKg) { this.weightKg = weightKg; }

    public void setParcelSize(ParcelSize parcelSize) { this.parcelSize = parcelSize; }

    public void setTransportMode(com.yadony.api.matching.TransportMode transportMode) { this.transportMode = transportMode; }
    public com.yadony.api.matching.ItemSize getItemSize() { return itemSize; }
    public void setItemSize(com.yadony.api.matching.ItemSize itemSize) { this.itemSize = itemSize; }
    public Integer getLengthCm() { return lengthCm; }
    public void setLengthCm(Integer lengthCm) { this.lengthCm = lengthCm; }
    public Integer getWidthCm() { return widthCm; }
    public void setWidthCm(Integer widthCm) { this.widthCm = widthCm; }
    public Integer getHeightCm() { return heightCm; }
    public void setHeightCm(Integer heightCm) { this.heightCm = heightCm; }
    public BigDecimal getVolumeM3() { return volumeM3; }
    public void setVolumeM3(BigDecimal volumeM3) { this.volumeM3 = volumeM3; }

    public void setContentCategory(String contentCategory) { this.contentCategory = contentCategory; }

    public void setDescription(String description) { this.description = description; }

    public void setTargetPriceEur(BigDecimal targetPriceEur) { this.targetPriceEur = targetPriceEur; }
    public void setPromoCode(String promoCode) { this.promoCode = promoCode; }

    public void setPhotoUrl(String photoUrl) { this.photoUrl = photoUrl; }

    public void setPickupNeighborhood(String pickupNeighborhood) { this.pickupNeighborhood = pickupNeighborhood; }

    public void setDeliveryNeighborhood(String deliveryNeighborhood) { this.deliveryNeighborhood = deliveryNeighborhood; }

    public void setStatus(PackageRequestStatus status) { this.status = status; }

    public void setStatusBeforeRemoval(PackageRequestStatus statusBeforeRemoval) { this.statusBeforeRemoval = statusBeforeRemoval; }

    public void setCurrency(String currency) { this.currency = currency; }

    public void setNegotiable(boolean negotiable) { this.negotiable = negotiable; }

    public void setAcceptedPaymentMethods(Set<PaymentMethod> acceptedPaymentMethods) { this.acceptedPaymentMethods = acceptedPaymentMethods; }

    public void setPickupAddressLabel(String pickupAddressLabel) { this.pickupAddressLabel = pickupAddressLabel; }

    public void setPickupLat(BigDecimal pickupLat) { this.pickupLat = pickupLat; }

    public void setPickupLng(BigDecimal pickupLng) { this.pickupLng = pickupLng; }

    public void setDeliveryAddressLabel(String deliveryAddressLabel) { this.deliveryAddressLabel = deliveryAddressLabel; }

    public void setDeliveryLat(BigDecimal deliveryLat) { this.deliveryLat = deliveryLat; }

    public void setDeliveryLng(BigDecimal deliveryLng) { this.deliveryLng = deliveryLng; }

    public void setRecipientName(String recipientName) { this.recipientName = recipientName; }

    public void setRecipientPhone(String recipientPhone) { this.recipientPhone = recipientPhone; }

    public void setRecipientCity(String recipientCity) { this.recipientCity = recipientCity; }

    public void setDisclaimerSignedAt(LocalDateTime disclaimerSignedAt) { this.disclaimerSignedAt = disclaimerSignedAt; }

    public void setDisclaimerSignedIp(String disclaimerSignedIp) { this.disclaimerSignedIp = disclaimerSignedIp; }

    public UUID getCommissionGridId() { return commissionGridId; }

    public void setCommissionGridId(UUID commissionGridId) { this.commissionGridId = commissionGridId; }
}
