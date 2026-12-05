package com.yadony.api.requests.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.requests.entity.ParcelSize;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public record PackageRequestSearchResponse(
    UUID id,
    String departureCity, String arrivalCity,
    BigDecimal departureLat, BigDecimal departureLng,
    BigDecimal arrivalLat, BigDecimal arrivalLng,
    LocalDate desiredDate, int dateToleranceDays,
    BigDecimal weightKg, ParcelSize parcelSize,
    /** Toujours sérialisé, null compris : null = « peu importe », clé absente = ancienne donnée (avion). */
    @JsonInclude(JsonInclude.Include.ALWAYS) TransportMode transportMode,
    String contentCategory,
    BigDecimal targetPriceEur, boolean negotiable, String photoUrl,
    String pickupNeighborhood, String deliveryNeighborhood,
    SenderPublicProfile sender,
    Set<PaymentMethod> acceptedPaymentMethods,
    /** Photos colis présignées (max 4, ordonnées). photoUrl = 1ère pour rétro-compat. */
    List<PackageRequestPhotoResponse> photos,
    /** True si le voyageur authentifié a mis cette demande en favori. False pour les appelants anonymes ou non-voyageurs. */
    boolean isFavorite,
    /** True si desiredDate ∈ [today, today + yadony.urgency.threshold-days] (bornes incluses, today en UTC). */
    boolean urgent,
    /** Score de compatibilité 0–100 avec le meilleur trajet actif du voyageur. Null hors filtre matchingMyTrips. */
    Integer matchScore,
    /** Trajet du voyageur retenu pour ce match. Null hors filtre matchingMyTrips. */
    UUID matchedTripId,
    /** Date de départ du trajet retenu. Null hors filtre matchingMyTrips. */
    LocalDate matchedTripDepartureDate,
    String currency,
    /** Moyens de paiement effectivement disponibles pour cette demande, du point de vue du
     *  voyageur qui la consulte : carte si ce voyageur a un compte Stripe Connect actif ET
     *  que la devise l'autorise, espèces toujours. Même règle que {@code AnnouncementResponse}
     *  (voir {@code AnnouncementPaymentRails}), calculée ici pour le voyageur appelant plutôt
     *  que pour un voyageur propriétaire fixe (une demande n'a pas de voyageur assigné). */
    Set<PaymentMethod> availablePaymentMethods,
    /**
     * Prix brut, commission Yadony incluse : ce que l'expéditeur paiera réellement, quand
     * {@code targetPriceEur} est le net que le voyageur toucherait. {@code null} si la demande
     * n'a pas de budget.
     *
     * <p>Ajouté par la décision produit A16. Cette surface ne servait que le net, si bien
     * qu'elle annonçait un tarif que personne ne paie, et différent de celui du détail de la
     * même demande. Le net reste servi : c'est l'information que cherche un voyageur, et il
     * ne révèle ici aucun taux privé (voir {@code PackageRequestSearchMapper#grossPriceEur}).
     */
    BigDecimal grossPriceEur,
    /**
     * Équivalent ESTIMÉ, dans la devise active du lecteur et au taux courant, du
     * PRIX AFFICHÉ par les clients ({@code grossPriceEur} quand il existe, sinon
     * {@code targetPriceEur}) : le repère « environ » doit convertir le même
     * montant que celui montré, pas un autre. Jamais le montant échangé, qui
     * reste dans la devise de la demande. {@code null} sans budget ou quand le
     * lecteur lit déjà dans la devise de la demande.
     */
    BigDecimal convertedDisplayPrice,
    /** Devise cible de {@code convertedDisplayPrice} : celle du lecteur. */
    String convertedCurrency,
    /** Personnes qui ont vu cette demande. Renseigné pour son seul expéditeur : {@code null}
     *  pour tout autre lecteur, qui ne doit jamais connaître l'audience d'une demande tierce.
     *  Voir {@link #withUniqueViewerCount}. */
    Long uniqueViewerCount,
    /**
     * Négociation EN COURS de l'appelant (voyageur) sur cette demande, pour la marquer sur la
     * carte et la liste du mode « Je voyage ». {@code null} quand l'appelant n'a aucun fil actif
     * sur la demande (aucun fil, ou fil terminé : accepté, refusé, annulé, expiré), pour un
     * visiteur anonyme et pour l'expéditeur lui-même. Champ additif (FLUTTER-NZ).
     */
    MyNegotiation myNegotiation,
    /**
     * Grille de commission figée sur la demande ({@code null} sans grille). Additif, en fin de
     * record : les cartes du fil servent le même brut que le détail, l'app s'en sert pour ses aperçus.
     */
    UUID commissionGridId,
    /**
     * Taille du colis (« S », « M », « L », « XL »), facultative. Toujours sérialisée, null compris :
     * null = taille non renseignée. Additif, en fin de record.
     */
    @JsonInclude(JsonInclude.Include.ALWAYS) String itemSize,
    /**
     * Valeur estimée du colis saisie par l'expéditeur, dans {@code parcelValueCurrency} ; null pour une demande
     * d'avant ou d'une ancienne app. Le voyageur inscrit la voit sur la carte, avant de proposer ; un invité lit
     * null, devise comprise, et pas de pastille ({@code GuestSession.parcelValueOrNull}). Toujours sérialisée
     * (null explicite). Additif, en fin de record.
     */
    @JsonInclude(JsonInclude.Include.ALWAYS) BigDecimal parcelValue,
    /** Devise de {@code parcelValue} ; null sans valeur. Toujours sérialisée (null explicite). */
    @JsonInclude(JsonInclude.Include.ALWAYS) String parcelValueCurrency,
    /**
     * Équivalent euros enregistré strictement supérieur à 500 €
     * ({@link com.yadony.api.common.customs.CustomsValuePolicy#THRESHOLD_EUR}) : pastille « Colis > 500 € ».
     * false sans valeur. Absent chez un ancien back : l'app le lit {@code false}.
     */
    boolean highValueParcel
) {
    /** Arité d'avant la valeur du colis : valeur et devise {@code null}, pas de pastille. */
    public PackageRequestSearchResponse(
            UUID id,
            String departureCity, String arrivalCity,
            BigDecimal departureLat, BigDecimal departureLng,
            BigDecimal arrivalLat, BigDecimal arrivalLng,
            LocalDate desiredDate, int dateToleranceDays,
            BigDecimal weightKg, ParcelSize parcelSize,
            TransportMode transportMode,
            String contentCategory,
            BigDecimal targetPriceEur, boolean negotiable, String photoUrl,
            String pickupNeighborhood, String deliveryNeighborhood,
            SenderPublicProfile sender,
            Set<PaymentMethod> acceptedPaymentMethods,
            List<PackageRequestPhotoResponse> photos,
            boolean isFavorite,
            boolean urgent,
            Integer matchScore,
            UUID matchedTripId,
            LocalDate matchedTripDepartureDate,
            String currency,
            Set<PaymentMethod> availablePaymentMethods,
            BigDecimal grossPriceEur,
            BigDecimal convertedDisplayPrice,
            String convertedCurrency,
            Long uniqueViewerCount,
            MyNegotiation myNegotiation,
            UUID commissionGridId,
            String itemSize) {
        this(id, departureCity, arrivalCity,
                departureLat, departureLng, arrivalLat, arrivalLng,
                desiredDate, dateToleranceDays,
                weightKg, parcelSize, transportMode, contentCategory,
                targetPriceEur, negotiable, photoUrl,
                pickupNeighborhood, deliveryNeighborhood,
                sender, acceptedPaymentMethods, photos, isFavorite, urgent,
                matchScore, matchedTripId, matchedTripDepartureDate, currency,
                availablePaymentMethods, grossPriceEur, convertedDisplayPrice, convertedCurrency,
                uniqueViewerCount, myNegotiation, commissionGridId, itemSize, null, null, false);
    }

    /** Arité d'avant {@code itemSize} : le champ y vaut {@code null}. */
    public PackageRequestSearchResponse(
            UUID id,
            String departureCity, String arrivalCity,
            BigDecimal departureLat, BigDecimal departureLng,
            BigDecimal arrivalLat, BigDecimal arrivalLng,
            LocalDate desiredDate, int dateToleranceDays,
            BigDecimal weightKg, ParcelSize parcelSize,
            TransportMode transportMode,
            String contentCategory,
            BigDecimal targetPriceEur, boolean negotiable, String photoUrl,
            String pickupNeighborhood, String deliveryNeighborhood,
            SenderPublicProfile sender,
            Set<PaymentMethod> acceptedPaymentMethods,
            List<PackageRequestPhotoResponse> photos,
            boolean isFavorite,
            boolean urgent,
            Integer matchScore,
            UUID matchedTripId,
            LocalDate matchedTripDepartureDate,
            String currency,
            Set<PaymentMethod> availablePaymentMethods,
            BigDecimal grossPriceEur,
            BigDecimal convertedDisplayPrice,
            String convertedCurrency,
            Long uniqueViewerCount,
            MyNegotiation myNegotiation,
            UUID commissionGridId) {
        this(id, departureCity, arrivalCity,
                departureLat, departureLng, arrivalLat, arrivalLng,
                desiredDate, dateToleranceDays,
                weightKg, parcelSize, transportMode, contentCategory,
                targetPriceEur, negotiable, photoUrl,
                pickupNeighborhood, deliveryNeighborhood,
                sender, acceptedPaymentMethods, photos, isFavorite, urgent,
                matchScore, matchedTripId, matchedTripDepartureDate, currency,
                availablePaymentMethods, grossPriceEur, convertedDisplayPrice, convertedCurrency,
                uniqueViewerCount, myNegotiation, commissionGridId, null);
    }

    /**
     * Arité d'avant {@code commissionGridId} : le champ y vaut {@code null}.
     */
    public PackageRequestSearchResponse(
            UUID id,
            String departureCity, String arrivalCity,
            BigDecimal departureLat, BigDecimal departureLng,
            BigDecimal arrivalLat, BigDecimal arrivalLng,
            LocalDate desiredDate, int dateToleranceDays,
            BigDecimal weightKg, ParcelSize parcelSize,
            TransportMode transportMode,
            String contentCategory,
            BigDecimal targetPriceEur, boolean negotiable, String photoUrl,
            String pickupNeighborhood, String deliveryNeighborhood,
            SenderPublicProfile sender,
            Set<PaymentMethod> acceptedPaymentMethods,
            List<PackageRequestPhotoResponse> photos,
            boolean isFavorite,
            boolean urgent,
            Integer matchScore,
            UUID matchedTripId,
            LocalDate matchedTripDepartureDate,
            String currency,
            Set<PaymentMethod> availablePaymentMethods,
            BigDecimal grossPriceEur,
            BigDecimal convertedDisplayPrice,
            String convertedCurrency,
            Long uniqueViewerCount,
            MyNegotiation myNegotiation) {
        this(id, departureCity, arrivalCity,
                departureLat, departureLng, arrivalLat, arrivalLng,
                desiredDate, dateToleranceDays,
                weightKg, parcelSize, transportMode, contentCategory,
                targetPriceEur, negotiable, photoUrl,
                pickupNeighborhood, deliveryNeighborhood,
                sender, acceptedPaymentMethods, photos, isFavorite, urgent,
                matchScore, matchedTripId, matchedTripDepartureDate, currency,
                availablePaymentMethods, grossPriceEur, convertedDisplayPrice, convertedCurrency,
                uniqueViewerCount, myNegotiation, null);
    }

    /**
     * Ancienne arité, sans {@code myNegotiation} : garde compilables les appelants qui ne
     * connaissent pas le champ (favoris, tests). Le champ y vaut {@code null}.
     */
    public PackageRequestSearchResponse(
            UUID id,
            String departureCity, String arrivalCity,
            BigDecimal departureLat, BigDecimal departureLng,
            BigDecimal arrivalLat, BigDecimal arrivalLng,
            LocalDate desiredDate, int dateToleranceDays,
            BigDecimal weightKg, ParcelSize parcelSize,
            TransportMode transportMode,
            String contentCategory,
            BigDecimal targetPriceEur, boolean negotiable, String photoUrl,
            String pickupNeighborhood, String deliveryNeighborhood,
            SenderPublicProfile sender,
            Set<PaymentMethod> acceptedPaymentMethods,
            List<PackageRequestPhotoResponse> photos,
            boolean isFavorite,
            boolean urgent,
            Integer matchScore,
            UUID matchedTripId,
            LocalDate matchedTripDepartureDate,
            String currency,
            Set<PaymentMethod> availablePaymentMethods,
            BigDecimal grossPriceEur,
            BigDecimal convertedDisplayPrice,
            String convertedCurrency,
            Long uniqueViewerCount) {
        this(id, departureCity, arrivalCity,
                departureLat, departureLng, arrivalLat, arrivalLng,
                desiredDate, dateToleranceDays,
                weightKg, parcelSize, transportMode, contentCategory,
                targetPriceEur, negotiable, photoUrl,
                pickupNeighborhood, deliveryNeighborhood,
                sender, acceptedPaymentMethods, photos, isFavorite, urgent,
                matchScore, matchedTripId, matchedTripDepartureDate, currency,
                availablePaymentMethods, grossPriceEur, convertedDisplayPrice, convertedCurrency,
                uniqueViewerCount, null);
    }

    /**
     * Fil de négociation actif du voyageur appelant sur la demande.
     *
     * @param threadId identifiant du fil, pour ouvrir directement la négociation
     * @param status   statut du fil, toujours actif : {@code OPEN}, {@code AWAITING_TRIP},
     *                 {@code AWAITING_PAYMENT}, {@code AWAITING_COMMISSION} ou {@code AWAITING_DEPOSIT}
     * @param myTurn   {@code true} quand l'action attendue revient au voyageur : répondre à une
     *                 proposition de l'expéditeur ({@code OPEN}, dernier message de l'expéditeur),
     *                 lier un trajet ({@code AWAITING_TRIP}) ou régler la commission
     *                 ({@code AWAITING_COMMISSION}). {@code false} quand il attend l'expéditeur
     *                 (sa propre proposition sans réponse, paiement ou dépôt mobile money en cours)
     */
    public record MyNegotiation(UUID threadId,
                                com.yadony.api.requests.entity.NegotiationThreadStatus status,
                                boolean myTurn) {}

    /** Copie portant la négociation de l'appelant, posée par {@code PackageRequestService}. */
    public PackageRequestSearchResponse withMyNegotiation(MyNegotiation myNegotiation) {
        return new PackageRequestSearchResponse(
                id, departureCity, arrivalCity,
                departureLat, departureLng, arrivalLat, arrivalLng,
                desiredDate, dateToleranceDays,
                weightKg, parcelSize, transportMode, contentCategory,
                targetPriceEur, negotiable, photoUrl,
                pickupNeighborhood, deliveryNeighborhood,
                sender, acceptedPaymentMethods, photos, isFavorite, urgent,
                matchScore, matchedTripId, matchedTripDepartureDate, currency,
                availablePaymentMethods, grossPriceEur, convertedDisplayPrice, convertedCurrency,
                uniqueViewerCount, myNegotiation, commissionGridId, itemSize,
                parcelValue, parcelValueCurrency, highValueParcel);
    }

    public record SenderPublicProfile(UUID id, String displayName, double averageRating, int totalRatings,
                                      boolean kycVerified, boolean gpPro, String avatarUrl) {
    }

    /** Copie enrichie de l'équivalent converti — même pattern que {@code AnnouncementSearchResponse}. */
    public PackageRequestSearchResponse withConvertedPrice(BigDecimal convertedDisplayPrice,
                                                           String convertedCurrency) {
        return new PackageRequestSearchResponse(
                id, departureCity, arrivalCity,
                departureLat, departureLng, arrivalLat, arrivalLng,
                desiredDate, dateToleranceDays,
                weightKg, parcelSize, transportMode, contentCategory,
                targetPriceEur, negotiable, photoUrl,
                pickupNeighborhood, deliveryNeighborhood,
                sender, acceptedPaymentMethods, photos, isFavorite, urgent,
                matchScore, matchedTripId, matchedTripDepartureDate, currency,
                availablePaymentMethods, grossPriceEur, convertedDisplayPrice, convertedCurrency,
                uniqueViewerCount, myNegotiation, commissionGridId, itemSize,
                parcelValue, parcelValueCurrency, highValueParcel);
    }

    /** Copie enrichie des informations de match. Utilisé uniquement quand matchingMyTrips est actif. */
    public PackageRequestSearchResponse withMatch(com.yadony.api.matching.MatchingService.MatchInfo info) {
        return new PackageRequestSearchResponse(
                id, departureCity, arrivalCity,
                departureLat, departureLng, arrivalLat, arrivalLng,
                desiredDate, dateToleranceDays,
                weightKg, parcelSize, transportMode, contentCategory,
                targetPriceEur, negotiable, photoUrl,
                pickupNeighborhood, deliveryNeighborhood,
                sender, acceptedPaymentMethods, photos, isFavorite, urgent,
                info.matchScore(), info.tripId(), info.tripDepartureDate(), currency,
                availablePaymentMethods, grossPriceEur, convertedDisplayPrice, convertedCurrency,
                uniqueViewerCount, myNegotiation, commissionGridId, itemSize,
                parcelValue, parcelValueCurrency, highValueParcel);
    }

    /** Copie portant l'audience, posée par {@code PackageRequestService} sur les seules demandes du lecteur. */
    public PackageRequestSearchResponse withUniqueViewerCount(Long uniqueViewerCount) {
        return new PackageRequestSearchResponse(
                id, departureCity, arrivalCity,
                departureLat, departureLng, arrivalLat, arrivalLng,
                desiredDate, dateToleranceDays,
                weightKg, parcelSize, transportMode, contentCategory,
                targetPriceEur, negotiable, photoUrl,
                pickupNeighborhood, deliveryNeighborhood,
                sender, acceptedPaymentMethods, photos, isFavorite, urgent,
                matchScore, matchedTripId, matchedTripDepartureDate, currency,
                availablePaymentMethods, grossPriceEur, convertedDisplayPrice, convertedCurrency,
                uniqueViewerCount, myNegotiation, commissionGridId, itemSize,
                parcelValue, parcelValueCurrency, highValueParcel);
    }
}
