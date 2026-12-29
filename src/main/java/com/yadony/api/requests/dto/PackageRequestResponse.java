package com.yadony.api.requests.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.requests.entity.ParcelSize;
import com.yadony.api.requests.entity.PackageRequestStatus;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public record PackageRequestResponse(
    UUID id, UUID senderId,
    String departureCity, String arrivalCity,
    LocalDate desiredDate, int dateToleranceDays,
    BigDecimal weightKg, ParcelSize parcelSize,
    /** Toujours sérialisé, null compris : null = « peu importe », clé absente = ancienne donnée (avion). */
    @JsonInclude(JsonInclude.Include.ALWAYS) TransportMode transportMode,
    String contentCategory,
    String description, BigDecimal targetPriceEur, String photoUrl,
    String pickupNeighborhood, String deliveryNeighborhood,
    PackageRequestStatus status,
    LocalDateTime createdAt,
    // Modèle B : champs négociation
    boolean negotiable,
    Set<PaymentMethod> acceptedPaymentMethods,
    /** Prix brut (commission incluse) affiché à l'expéditeur — null si pas de budget. */
    BigDecimal grossPriceEur,
    /** Photos colis présignées (max 4, ordonnées). photoUrl = 1ère pour rétro-compat. */
    List<PackageRequestPhotoResponse> photos,
    /** Thread de négociation ACTIF du voyageur appelant sur cette demande (null s'il n'en a pas). */
    UUID viewerThreadId,
    /** Statut de ce thread (OPEN, AWAITING_TRIP, AWAITING_PAYMENT, ACCEPTED) — null sinon. */
    String viewerThreadStatus,
    /** Code promo saisi à la publication (brut, null si aucun) — pré-remplit l'édition. */
    String promoCode,
    String currency,
    /** Moyens de paiement effectivement disponibles pour cette demande, du point de vue du
     *  voyageur qui la consulte : carte si ce voyageur a un compte Stripe Connect actif ET
     *  que la devise l'autorise, espèces toujours. Même règle que {@code AnnouncementResponse}
     *  (voir {@code AnnouncementPaymentRails}), calculée ici pour le voyageur appelant plutôt
     *  que pour un voyageur propriétaire fixe (une demande n'a pas de voyageur assigné). */
    Set<PaymentMethod> availablePaymentMethods,
    /**
     * Équivalent ESTIMÉ, dans la devise active du lecteur et au taux courant, du
     * PRIX AFFICHÉ ({@code grossPriceEur} sinon {@code targetPriceEur}) — repère
     * de lecture (« environ »), jamais le montant échangé. {@code null} sans
     * budget ou même devise.
     */
    BigDecimal convertedDisplayPrice,
    /** Devise cible de {@code convertedDisplayPrice} : celle du lecteur. */
    String convertedCurrency,
    /**
     * {@code true} quand la demande a été retirée par la modération. {@code status} vaut
     * alors {@code CANCELLED} : l'app plante sur un statut inconnu, REMOVED_BY_ADMIN n'est
     * jamais exposé tel quel côté mobile.
     */
    boolean moderationRemoved,
    /**
     * Grille de commission figée sur la demande ({@code null} pour une demande sans grille).
     * Additif, en fin de record : l'app s'en sert pour ses aperçus.
     */
    UUID commissionGridId,
    /**
     * Taille du colis (« S », « M », « L », « XL »), facultative. Toujours sérialisée, null compris :
     * null = taille non renseignée. Additif, en fin de record.
     */
    @JsonInclude(JsonInclude.Include.ALWAYS) String itemSize,
    /**
     * Dimensions du colis en cm et volume en m³ (bateau, lot 3). Toujours sérialisés, null compris (comme
     * {@code transportMode} et {@code itemSize}) : null = non renseignés. Le volume est calculé côté serveur
     * à partir des trois dimensions ({@code ParcelFitRules.volumeM3}), jamais lu du client. Additifs, en fin
     * de record.
     */
    @JsonInclude(JsonInclude.Include.ALWAYS) Integer lengthCm,
    @JsonInclude(JsonInclude.Include.ALWAYS) Integer widthCm,
    @JsonInclude(JsonInclude.Include.ALWAYS) Integer heightCm,
    @JsonInclude(JsonInclude.Include.ALWAYS) BigDecimal volumeM3,
    /**
     * Valeur estimée du colis saisie par l'expéditeur, dans {@code parcelValueCurrency} ; null pour une demande
     * d'avant ou d'une ancienne app. Servie aux comptes inscrits (le voyageur sait ce qu'il accepte de porter),
     * null pour un invité ({@code GuestSession.parcelValueOrNull}), comme sa devise ; la pastille y est alors
     * false. Toujours sérialisée (null explicite). Additif, en fin de record.
     */
    @JsonInclude(JsonInclude.Include.ALWAYS) BigDecimal parcelValue,
    /** Devise de {@code parcelValue} ; null sans valeur. Toujours sérialisée (null explicite). */
    @JsonInclude(JsonInclude.Include.ALWAYS) String parcelValueCurrency,
    /**
     * Équivalent euros enregistré strictement supérieur à 500 €
     * ({@link com.yadony.api.common.customs.CustomsValuePolicy#THRESHOLD_EUR}) : pastille « Colis > 500 € ».
     * Lu sur l'équivalent figé à la saisie, jamais reconverti au taux du jour ; false sans valeur. Absent chez
     * un ancien back : l'app le lit {@code false}.
     */
    boolean highValueParcel,
    /**
     * Pays ISO-2 des deux villes, déduits du référentiel des villes ; servis par le détail seulement, absents
     * ailleurs ou quand la ville est inconnue. L'app s'en sert pour proposer un trajet proche
     * ({@link com.yadony.api.matching.CorridorProximity}). Additifs, en fin de record.
     */
    String departureCountryCode,
    String arrivalCountryCode
) {
    /** Constructeur de compatibilité, sans pays (null) : l'arité d'avant le trajet proche. */
    public PackageRequestResponse(
            UUID id, UUID senderId,
            String departureCity, String arrivalCity,
            LocalDate desiredDate, int dateToleranceDays,
            BigDecimal weightKg, ParcelSize parcelSize,
            TransportMode transportMode,
            String contentCategory,
            String description, BigDecimal targetPriceEur, String photoUrl,
            String pickupNeighborhood, String deliveryNeighborhood,
            PackageRequestStatus status,
            LocalDateTime createdAt,
            boolean negotiable,
            Set<PaymentMethod> acceptedPaymentMethods,
            BigDecimal grossPriceEur,
            List<PackageRequestPhotoResponse> photos,
            UUID viewerThreadId,
            String viewerThreadStatus,
            String promoCode,
            String currency,
            Set<PaymentMethod> availablePaymentMethods,
            BigDecimal convertedDisplayPrice,
            String convertedCurrency,
            boolean moderationRemoved,
            UUID commissionGridId,
            String itemSize,
            Integer lengthCm, Integer widthCm, Integer heightCm, BigDecimal volumeM3,
            BigDecimal parcelValue, String parcelValueCurrency, boolean highValueParcel) {
        this(id, senderId, departureCity, arrivalCity, desiredDate, dateToleranceDays, weightKg, parcelSize,
            transportMode, contentCategory, description, targetPriceEur, photoUrl, pickupNeighborhood,
            deliveryNeighborhood, status, createdAt, negotiable, acceptedPaymentMethods, grossPriceEur, photos,
            viewerThreadId, viewerThreadStatus, promoCode, currency, availablePaymentMethods,
            convertedDisplayPrice, convertedCurrency, moderationRemoved, commissionGridId, itemSize,
            lengthCm, widthCm, heightCm, volumeM3, parcelValue, parcelValueCurrency, highValueParcel, null, null);
    }

    /** Constructeur de compatibilité, sans valeur du colis (null, pas de pastille) : l'arité d'avant la douane. */
    public PackageRequestResponse(
            UUID id, UUID senderId,
            String departureCity, String arrivalCity,
            LocalDate desiredDate, int dateToleranceDays,
            BigDecimal weightKg, ParcelSize parcelSize,
            TransportMode transportMode,
            String contentCategory,
            String description, BigDecimal targetPriceEur, String photoUrl,
            String pickupNeighborhood, String deliveryNeighborhood,
            PackageRequestStatus status,
            LocalDateTime createdAt,
            boolean negotiable,
            Set<PaymentMethod> acceptedPaymentMethods,
            BigDecimal grossPriceEur,
            List<PackageRequestPhotoResponse> photos,
            UUID viewerThreadId,
            String viewerThreadStatus,
            String promoCode,
            String currency,
            Set<PaymentMethod> availablePaymentMethods,
            BigDecimal convertedDisplayPrice,
            String convertedCurrency,
            boolean moderationRemoved,
            UUID commissionGridId,
            String itemSize,
            Integer lengthCm, Integer widthCm, Integer heightCm, BigDecimal volumeM3) {
        this(id, senderId, departureCity, arrivalCity, desiredDate, dateToleranceDays, weightKg, parcelSize,
            transportMode, contentCategory, description, targetPriceEur, photoUrl, pickupNeighborhood,
            deliveryNeighborhood, status, createdAt, negotiable, acceptedPaymentMethods, grossPriceEur, photos,
            viewerThreadId, viewerThreadStatus, promoCode, currency, availablePaymentMethods,
            convertedDisplayPrice, convertedCurrency, moderationRemoved, commissionGridId, itemSize,
            lengthCm, widthCm, heightCm, volumeM3, null, null, false);
    }

    /** Constructeur de compatibilité, sans dimensions ni volume (null) : l'arité d'avant le lot 3 bateau. */
    public PackageRequestResponse(
            UUID id, UUID senderId,
            String departureCity, String arrivalCity,
            LocalDate desiredDate, int dateToleranceDays,
            BigDecimal weightKg, ParcelSize parcelSize,
            TransportMode transportMode,
            String contentCategory,
            String description, BigDecimal targetPriceEur, String photoUrl,
            String pickupNeighborhood, String deliveryNeighborhood,
            PackageRequestStatus status,
            LocalDateTime createdAt,
            boolean negotiable,
            Set<PaymentMethod> acceptedPaymentMethods,
            BigDecimal grossPriceEur,
            List<PackageRequestPhotoResponse> photos,
            UUID viewerThreadId,
            String viewerThreadStatus,
            String promoCode,
            String currency,
            Set<PaymentMethod> availablePaymentMethods,
            BigDecimal convertedDisplayPrice,
            String convertedCurrency,
            boolean moderationRemoved,
            UUID commissionGridId,
            String itemSize) {
        this(id, senderId, departureCity, arrivalCity, desiredDate, dateToleranceDays, weightKg, parcelSize,
            transportMode, contentCategory, description, targetPriceEur, photoUrl, pickupNeighborhood,
            deliveryNeighborhood, status, createdAt, negotiable, acceptedPaymentMethods, grossPriceEur, photos,
            viewerThreadId, viewerThreadStatus, promoCode, currency, availablePaymentMethods,
            convertedDisplayPrice, convertedCurrency, moderationRemoved, commissionGridId, itemSize,
            null, null, null, null);
    }

    /** Constructeur de compatibilité, sans {@code itemSize} (null) : l'arité d'avant la taille. */
    public PackageRequestResponse(
            UUID id, UUID senderId,
            String departureCity, String arrivalCity,
            LocalDate desiredDate, int dateToleranceDays,
            BigDecimal weightKg, ParcelSize parcelSize,
            TransportMode transportMode,
            String contentCategory,
            String description, BigDecimal targetPriceEur, String photoUrl,
            String pickupNeighborhood, String deliveryNeighborhood,
            PackageRequestStatus status,
            LocalDateTime createdAt,
            boolean negotiable,
            Set<PaymentMethod> acceptedPaymentMethods,
            BigDecimal grossPriceEur,
            List<PackageRequestPhotoResponse> photos,
            UUID viewerThreadId,
            String viewerThreadStatus,
            String promoCode,
            String currency,
            Set<PaymentMethod> availablePaymentMethods,
            BigDecimal convertedDisplayPrice,
            String convertedCurrency,
            boolean moderationRemoved,
            UUID commissionGridId) {
        this(id, senderId, departureCity, arrivalCity, desiredDate, dateToleranceDays, weightKg, parcelSize,
            transportMode, contentCategory, description, targetPriceEur, photoUrl, pickupNeighborhood,
            deliveryNeighborhood, status, createdAt, negotiable, acceptedPaymentMethods, grossPriceEur, photos,
            viewerThreadId, viewerThreadStatus, promoCode, currency, availablePaymentMethods,
            convertedDisplayPrice, convertedCurrency, moderationRemoved, commissionGridId, null);
    }

    /** Constructeur de compatibilité, sans {@code commissionGridId} (null). */
    public PackageRequestResponse(
            UUID id, UUID senderId,
            String departureCity, String arrivalCity,
            LocalDate desiredDate, int dateToleranceDays,
            BigDecimal weightKg, ParcelSize parcelSize,
            TransportMode transportMode,
            String contentCategory,
            String description, BigDecimal targetPriceEur, String photoUrl,
            String pickupNeighborhood, String deliveryNeighborhood,
            PackageRequestStatus status,
            LocalDateTime createdAt,
            boolean negotiable,
            Set<PaymentMethod> acceptedPaymentMethods,
            BigDecimal grossPriceEur,
            List<PackageRequestPhotoResponse> photos,
            UUID viewerThreadId,
            String viewerThreadStatus,
            String promoCode,
            String currency,
            Set<PaymentMethod> availablePaymentMethods,
            BigDecimal convertedDisplayPrice,
            String convertedCurrency,
            boolean moderationRemoved) {
        this(id, senderId, departureCity, arrivalCity, desiredDate, dateToleranceDays, weightKg, parcelSize,
            transportMode, contentCategory, description, targetPriceEur, photoUrl, pickupNeighborhood,
            deliveryNeighborhood, status, createdAt, negotiable, acceptedPaymentMethods, grossPriceEur, photos,
            viewerThreadId, viewerThreadStatus, promoCode, currency, availablePaymentMethods,
            convertedDisplayPrice, convertedCurrency, moderationRemoved, null);
    }

    /** Constructeur de compatibilité, sans {@code moderationRemoved} (faux). */
    public PackageRequestResponse(
            UUID id, UUID senderId,
            String departureCity, String arrivalCity,
            LocalDate desiredDate, int dateToleranceDays,
            BigDecimal weightKg, ParcelSize parcelSize,
            TransportMode transportMode,
            String contentCategory,
            String description, BigDecimal targetPriceEur, String photoUrl,
            String pickupNeighborhood, String deliveryNeighborhood,
            PackageRequestStatus status,
            LocalDateTime createdAt,
            boolean negotiable,
            Set<PaymentMethod> acceptedPaymentMethods,
            BigDecimal grossPriceEur,
            List<PackageRequestPhotoResponse> photos,
            UUID viewerThreadId,
            String viewerThreadStatus,
            String promoCode,
            String currency,
            Set<PaymentMethod> availablePaymentMethods,
            BigDecimal convertedDisplayPrice,
            String convertedCurrency) {
        this(id, senderId, departureCity, arrivalCity, desiredDate, dateToleranceDays, weightKg, parcelSize,
            transportMode, contentCategory, description, targetPriceEur, photoUrl, pickupNeighborhood,
            deliveryNeighborhood, status, createdAt, negotiable, acceptedPaymentMethods, grossPriceEur, photos,
            viewerThreadId, viewerThreadStatus, promoCode, currency, availablePaymentMethods,
            convertedDisplayPrice, convertedCurrency, false);
    }

    /** Constructeur de compatibilité (sans promoCode/currency/availablePaymentMethods) — évite de retoucher tous les tests. */
    public PackageRequestResponse(
            UUID id, UUID senderId,
            String departureCity, String arrivalCity,
            LocalDate desiredDate, int dateToleranceDays,
            BigDecimal weightKg, ParcelSize parcelSize,
            TransportMode transportMode,
            String contentCategory,
            String description, BigDecimal targetPriceEur, String photoUrl,
            String pickupNeighborhood, String deliveryNeighborhood,
            PackageRequestStatus status,
            LocalDateTime createdAt,
            boolean negotiable,
            Set<PaymentMethod> acceptedPaymentMethods,
            BigDecimal grossPriceEur,
            List<PackageRequestPhotoResponse> photos,
            UUID viewerThreadId,
            String viewerThreadStatus) {
        this(id, senderId, departureCity, arrivalCity, desiredDate, dateToleranceDays, weightKg, parcelSize,
            transportMode, contentCategory, description, targetPriceEur, photoUrl, pickupNeighborhood,
            deliveryNeighborhood, status, createdAt, negotiable, acceptedPaymentMethods, grossPriceEur, photos,
            viewerThreadId, viewerThreadStatus, null, "EUR", Set.of(PaymentMethod.CASH), null, null);
    }

    /** Copie enrichie de l'équivalent converti — même pattern que le fil de recherche. */
    public PackageRequestResponse withConvertedPrice(BigDecimal convertedDisplayPrice,
                                                     String convertedCurrency) {
        return new PackageRequestResponse(
            id, senderId, departureCity, arrivalCity, desiredDate, dateToleranceDays, weightKg, parcelSize,
            transportMode, contentCategory, description, targetPriceEur, photoUrl, pickupNeighborhood,
            deliveryNeighborhood, status, createdAt, negotiable, acceptedPaymentMethods, grossPriceEur, photos,
            viewerThreadId, viewerThreadStatus, promoCode, currency, availablePaymentMethods,
            convertedDisplayPrice, convertedCurrency, moderationRemoved, commissionGridId, itemSize,
            lengthCm, widthCm, heightCm, volumeM3, parcelValue, parcelValueCurrency, highValueParcel,
            departureCountryCode, arrivalCountryCode);
    }

    /** Même réponse, avec les pays des deux villes. */
    public PackageRequestResponse withCountryCodes(String departureCountryCode, String arrivalCountryCode) {
        return new PackageRequestResponse(
            id, senderId, departureCity, arrivalCity, desiredDate, dateToleranceDays, weightKg, parcelSize,
            transportMode, contentCategory, description, targetPriceEur, photoUrl, pickupNeighborhood,
            deliveryNeighborhood, status, createdAt, negotiable, acceptedPaymentMethods, grossPriceEur, photos,
            viewerThreadId, viewerThreadStatus, promoCode, currency, availablePaymentMethods,
            convertedDisplayPrice, convertedCurrency, moderationRemoved, commissionGridId, itemSize,
            lengthCm, widthCm, heightCm, volumeM3, parcelValue, parcelValueCurrency, highValueParcel,
            departureCountryCode, arrivalCountryCode);
    }
}
