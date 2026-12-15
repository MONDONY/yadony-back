package com.yadony.api.matching.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.yadony.api.payments.cash.PaymentMethod;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public record AnnouncementSearchResponse(
        UUID id,
        UUID travelerId,
        String departureCity,
        String arrivalCity,
        LocalDate departureDate,
        @JsonFormat(pattern = "HH:mm") LocalTime departureTime,
        @JsonFormat(pattern = "HH:mm") LocalTime arrivalTime,
        /** Date d'arrivée si différente du départ (vol de nuit) ; null = même jour. */
        LocalDate arrivalDate,
        AddressDto pickupAddress,
        AddressDto deliveryAddress,
        BigDecimal availableKg,
        BigDecimal totalKg,
        BigDecimal pricePerKg,
        BigDecimal pricePerKgDisplay,
        com.yadony.api.matching.TransportMode transportMode,
        /** Escales d'un trajet en avion (FLUTTER-GE) : 0 direct, 1, 2 = deux ou plus ; null = non renseigné. */
        Integer stopsCount,
        String status,
        long bidsCount,
        TravelerProfileDto traveler,
        String description,
        List<String> acceptedContentTypes,
        List<String> refusedTypes,
        List<String> acceptedPaymentMethods,
        com.yadony.api.matching.CapacityUnit capacityUnit,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        com.yadony.api.matching.PricingMode pricingMode,
        List<AnnouncementPriceGridItemResponse> priceGridItems,
        LocalDateTime handoverDeadline,
        boolean isFavorite,
        boolean urgent,
        String currency,
        /** Le voyageur accepte les propositions de prix : pilote le badge « prix
         *  négociable » du feed et l'entrée vers le fil de négociation. */
        boolean negotiable,
        /** Moyens de paiement effectivement disponibles pour ce trajet : carte si le voyageur
         *  a un compte Stripe Connect actif ET que la devise l'autorise, espèces toujours.
         *  Calculé côté serveur (voir AnnouncementPaymentRails) pour que le front n'ait pas à
         *  rejouer la règle. */
        Set<PaymentMethod> availablePaymentMethods,
        /** Équivalent de {@code pricePerKg} converti dans la devise du lecteur (fil devenu
         *  multidevise, Tâche 10). {@code null} quand {@code pricePerKg} est lui-même null
         *  (mode MIXED sans prix au kilo) ou que le contexte de mapping n'a pas de lecteur
         *  identifié (ex. favoris). Voir {@link #withConvertedPrice}. */
        BigDecimal convertedPricePerKg,
        /** Devise cible de {@code convertedPricePerKg} et de {@code pricePerKgDisplayConverted} :
         *  celle du lecteur. Même valeur que {@code currency} quand l'annonce est déjà dans la
         *  devise du lecteur. */
        String convertedCurrency,
        /**
         * Équivalent de {@code pricePerKgDisplay}, le prix BRUT payé par l'expéditeur, converti
         * dans la devise du lecteur.
         *
         * <p>Ajouté par la décision produit A16. {@code convertedPricePerKg} étant le net, il
         * est masqué pour une session anonyme : sans ce champ, un visiteur perdait toute
         * conversion de devise et lisait un prix dans la devise de l'annonce seulement. Servi à
         * tous, invités compris, et ne révèle rien de plus que {@code pricePerKgDisplay} dont il
         * n'est qu'une expression dans une autre unité.
         *
         * <p>{@code null} quand {@code pricePerKgDisplay} l'est (mode MIXED sans prix au kilo)
         * ou que le contexte de mapping n'a pas de lecteur identifié (ex. favoris).
         */
        BigDecimal pricePerKgDisplayConverted,
        /** Personnes qui ont vu ce trajet. Renseigné pour son seul voyageur : {@code null} pour
         *  tout autre lecteur, qui ne doit jamais connaître l'audience d'un trajet tiers. Voir
         *  {@link #withUniqueViewerCount}. */
        Long uniqueViewerCount,
        /**
         * Fuseau IANA de la ville de départ (ex. « Europe/Paris »), YADONY-FLUTTER-PROD-1R.
         * Les dates/heures {@code LocalDateTime} (dont {@code handoverDeadline}) sont en UTC :
         * le client s'en sert pour les afficher à l'heure de la ville de départ. Champ ajouté,
         * optionnel pour les anciens clients.
         */
        String departureTimezone,
        /** Taille maximale d'un colis (S, M, L, XL), route seulement ; null = non renseignée. Toujours
         *  sérialisée (null explicite), champ ajouté. */
        @JsonInclude(JsonInclude.Include.ALWAYS) String maxItemSize,
        /** Poids maximal par colis en kg, route et bateau ; null = non renseigné. Toujours sérialisé. */
        @JsonInclude(JsonInclude.Include.ALWAYS) BigDecimal maxParcelWeightKg,
        /** Bateau : fin de la fourchette d'arrivée estimée ({@code arrivalDate} = début) ; null hors
         *  bateau. Toujours sérialisé, comme les quatre champs suivants. */
        @JsonInclude(JsonInclude.Include.ALWAYS) LocalDate arrivalDateMax,
        /** Bateau : volume proposé en m³ (capacité initiale) ; null sans volume. */
        @JsonInclude(JsonInclude.Include.ALWAYS) BigDecimal volumeCapacityM3,
        /** Bateau : volume restant en m³ ; null sans volume. */
        @JsonInclude(JsonInclude.Include.ALWAYS) BigDecimal availableVolumeM3,
        /** Bateau au m³ : prix NET voyageur au m³, masqué (null) pour un invité comme {@code pricePerKg}. */
        @JsonInclude(JsonInclude.Include.ALWAYS) BigDecimal pricePerM3,
        /** Prix au m³ payé par l'expéditeur (brut, servi à tous, même règle que {@code pricePerKgDisplay}). */
        @JsonInclude(JsonInclude.Include.ALWAYS) BigDecimal pricePerM3Display,
        /** Nombre de personnes qui aiment ce trajet ; 0 sans j'aime. Servi à tout lecteur. */
        long likeCount,
        /** Le lecteur connecté aime ce trajet ; toujours faux pour un lecteur anonyme. */
        boolean likedByMe,
        /** Trajet de société : son porteur, dès qu'il est associé (jamais de numéro de téléphone) ; absent sinon. */
        com.yadony.api.company.dto.CarrierView carrier,
        /** Trajet de société : {@code ASSIGNED}, {@code PENDING} (« voyageur à confirmer ») ou
         *  {@code COMPANY_FALLBACK} (la société est le voyageur) ; absent pour un trajet ordinaire. */
        String carrierState,
        /** Autres dates de la série de trajets récurrents que cette carte représente dans la recherche
         *  (hors cette annonce, par date croissante) ; absent d'une annonce isolée. */
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<SeriesDateResponse> otherDates
) {
    /** Arité d'avant le porteur et les séries : trajet sans porteur, sans état ni autre date. */
    public AnnouncementSearchResponse(
            UUID id, UUID travelerId, String departureCity, String arrivalCity, LocalDate departureDate,
            LocalTime departureTime, LocalTime arrivalTime, LocalDate arrivalDate,
            AddressDto pickupAddress, AddressDto deliveryAddress, BigDecimal availableKg, BigDecimal totalKg,
            BigDecimal pricePerKg, BigDecimal pricePerKgDisplay,
            com.yadony.api.matching.TransportMode transportMode, Integer stopsCount, String status,
            long bidsCount, TravelerProfileDto traveler, String description,
            List<String> acceptedContentTypes, List<String> refusedTypes, List<String> acceptedPaymentMethods,
            com.yadony.api.matching.CapacityUnit capacityUnit, LocalDateTime createdAt, LocalDateTime updatedAt,
            com.yadony.api.matching.PricingMode pricingMode, List<AnnouncementPriceGridItemResponse> priceGridItems,
            LocalDateTime handoverDeadline, boolean isFavorite, boolean urgent, String currency, boolean negotiable,
            Set<PaymentMethod> availablePaymentMethods, BigDecimal convertedPricePerKg, String convertedCurrency,
            BigDecimal pricePerKgDisplayConverted, Long uniqueViewerCount, String departureTimezone,
            String maxItemSize, BigDecimal maxParcelWeightKg, LocalDate arrivalDateMax,
            BigDecimal volumeCapacityM3, BigDecimal availableVolumeM3, BigDecimal pricePerM3,
            BigDecimal pricePerM3Display, long likeCount, boolean likedByMe) {
        this(id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, traveler, description, acceptedContentTypes,
                refusedTypes, acceptedPaymentMethods, capacityUnit, createdAt, updatedAt, pricingMode,
                priceGridItems, handoverDeadline, isFavorite, urgent, currency, negotiable,
                availablePaymentMethods, convertedPricePerKg, convertedCurrency, pricePerKgDisplayConverted,
                uniqueViewerCount, departureTimezone, maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display,
                likeCount, likedByMe, null, null, null);
    }

    /** Arité d'avant les j'aime : {@code likeCount} 0 et {@code likedByMe} faux. */
    public AnnouncementSearchResponse(
            UUID id, UUID travelerId, String departureCity, String arrivalCity, LocalDate departureDate,
            LocalTime departureTime, LocalTime arrivalTime, LocalDate arrivalDate,
            AddressDto pickupAddress, AddressDto deliveryAddress, BigDecimal availableKg, BigDecimal totalKg,
            BigDecimal pricePerKg, BigDecimal pricePerKgDisplay,
            com.yadony.api.matching.TransportMode transportMode, Integer stopsCount, String status,
            long bidsCount, TravelerProfileDto traveler, String description,
            List<String> acceptedContentTypes, List<String> refusedTypes, List<String> acceptedPaymentMethods,
            com.yadony.api.matching.CapacityUnit capacityUnit, LocalDateTime createdAt, LocalDateTime updatedAt,
            com.yadony.api.matching.PricingMode pricingMode, List<AnnouncementPriceGridItemResponse> priceGridItems,
            LocalDateTime handoverDeadline, boolean isFavorite, boolean urgent, String currency, boolean negotiable,
            Set<PaymentMethod> availablePaymentMethods, BigDecimal convertedPricePerKg, String convertedCurrency,
            BigDecimal pricePerKgDisplayConverted, Long uniqueViewerCount, String departureTimezone,
            String maxItemSize, BigDecimal maxParcelWeightKg, LocalDate arrivalDateMax,
            BigDecimal volumeCapacityM3, BigDecimal availableVolumeM3, BigDecimal pricePerM3,
            BigDecimal pricePerM3Display) {
        this(id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, traveler, description, acceptedContentTypes,
                refusedTypes, acceptedPaymentMethods, capacityUnit, createdAt, updatedAt, pricingMode,
                priceGridItems, handoverDeadline, isFavorite, urgent, currency, negotiable,
                availablePaymentMethods, convertedPricePerKg, convertedCurrency, pricePerKgDisplayConverted,
                uniqueViewerCount, departureTimezone, maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display,
                0L, false);
    }

    /** Arité d'avant le bateau : champs bateau nuls (appelants qui ne les lisent pas). */
    public AnnouncementSearchResponse(
            UUID id, UUID travelerId, String departureCity, String arrivalCity, LocalDate departureDate,
            LocalTime departureTime, LocalTime arrivalTime, LocalDate arrivalDate,
            AddressDto pickupAddress, AddressDto deliveryAddress, BigDecimal availableKg, BigDecimal totalKg,
            BigDecimal pricePerKg, BigDecimal pricePerKgDisplay,
            com.yadony.api.matching.TransportMode transportMode, Integer stopsCount, String status,
            long bidsCount, TravelerProfileDto traveler, String description,
            List<String> acceptedContentTypes, List<String> refusedTypes, List<String> acceptedPaymentMethods,
            com.yadony.api.matching.CapacityUnit capacityUnit, LocalDateTime createdAt, LocalDateTime updatedAt,
            com.yadony.api.matching.PricingMode pricingMode, List<AnnouncementPriceGridItemResponse> priceGridItems,
            LocalDateTime handoverDeadline, boolean isFavorite, boolean urgent, String currency, boolean negotiable,
            Set<PaymentMethod> availablePaymentMethods, BigDecimal convertedPricePerKg, String convertedCurrency,
            BigDecimal pricePerKgDisplayConverted, Long uniqueViewerCount, String departureTimezone,
            String maxItemSize, BigDecimal maxParcelWeightKg) {
        this(id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, traveler, description, acceptedContentTypes,
                refusedTypes, acceptedPaymentMethods, capacityUnit, createdAt, updatedAt, pricingMode,
                priceGridItems, handoverDeadline, isFavorite, urgent, currency, negotiable,
                availablePaymentMethods, convertedPricePerKg, convertedCurrency, pricePerKgDisplayConverted,
                uniqueViewerCount, departureTimezone, maxItemSize, maxParcelWeightKg,
                null, null, null, null, null);
    }

    /**
     * Copie enrichie des prix convertis dans la devise du lecteur. Utilisé par
     * {@code AnnouncementService.searchAnnouncements} une fois les prix originaux mappés, pour ne
     * pas faire porter la conversion (dépendante du lecteur) au mapper partagé avec les favoris.
     */
    public AnnouncementSearchResponse withConvertedPrice(BigDecimal convertedPricePerKg,
                                                         String convertedCurrency,
                                                         BigDecimal pricePerKgDisplayConverted) {
        return new AnnouncementSearchResponse(
                id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, traveler, description, acceptedContentTypes, refusedTypes,
                acceptedPaymentMethods, capacityUnit, createdAt, updatedAt, pricingMode, priceGridItems,
                handoverDeadline, isFavorite, urgent, currency, negotiable, availablePaymentMethods,
                convertedPricePerKg, convertedCurrency, pricePerKgDisplayConverted, uniqueViewerCount,
                departureTimezone, maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display,
                likeCount, likedByMe, carrier, carrierState, otherDates);
    }

    /**
     * Copie portant l'audience du trajet, posée par {@code AnnouncementService.searchAnnouncements}
     * sur les seuls trajets du lecteur.
     */
    public AnnouncementSearchResponse withUniqueViewerCount(Long uniqueViewerCount) {
        return new AnnouncementSearchResponse(
                id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, traveler, description, acceptedContentTypes, refusedTypes,
                acceptedPaymentMethods, capacityUnit, createdAt, updatedAt, pricingMode, priceGridItems,
                handoverDeadline, isFavorite, urgent, currency, negotiable, availablePaymentMethods,
                convertedPricePerKg, convertedCurrency, pricePerKgDisplayConverted, uniqueViewerCount,
                departureTimezone, maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display,
                likeCount, likedByMe, carrier, carrierState, otherDates);
    }

    /** Copie portant le nombre de j'aime du trajet et l'état « j'aime » du lecteur. */
    public AnnouncementSearchResponse withLikes(long likeCount, boolean likedByMe) {
        return new AnnouncementSearchResponse(
                id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, traveler, description, acceptedContentTypes, refusedTypes,
                acceptedPaymentMethods, capacityUnit, createdAt, updatedAt, pricingMode, priceGridItems,
                handoverDeadline, isFavorite, urgent, currency, negotiable, availablePaymentMethods,
                convertedPricePerKg, convertedCurrency, pricePerKgDisplayConverted, uniqueViewerCount,
                departureTimezone, maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display,
                likeCount, likedByMe, carrier, carrierState, otherDates);
    }

    /**
     * Copie sans adresse (point de remise ni d'arrivée), pour les trajets compatibles avec une commande en ligne : le
     * lieu de remise se convient dans la discussion, jamais dans une liste.
     */
    public AnnouncementSearchResponse withoutAddresses() {
        return new AnnouncementSearchResponse(
                id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                null, null, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, traveler, description, acceptedContentTypes, refusedTypes,
                acceptedPaymentMethods, capacityUnit, createdAt, updatedAt, pricingMode, priceGridItems,
                handoverDeadline, isFavorite, urgent, currency, negotiable, availablePaymentMethods,
                convertedPricePerKg, convertedCurrency, pricePerKgDisplayConverted, uniqueViewerCount,
                departureTimezone, maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display,
                likeCount, likedByMe, carrier, carrierState, otherDates);
    }

    /** Copie portant le porteur et l'état d'un trajet de société, posés par {@code AnnouncementSearchMapper}. */
    public AnnouncementSearchResponse withCarrier(com.yadony.api.company.dto.CarrierView carrier,
                                                  String carrierState) {
        return new AnnouncementSearchResponse(
                id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, traveler, description, acceptedContentTypes, refusedTypes,
                acceptedPaymentMethods, capacityUnit, createdAt, updatedAt, pricingMode, priceGridItems,
                handoverDeadline, isFavorite, urgent, currency, negotiable, availablePaymentMethods,
                convertedPricePerKg, convertedCurrency, pricePerKgDisplayConverted, uniqueViewerCount,
                departureTimezone, maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display,
                likeCount, likedByMe, carrier, carrierState, otherDates);
    }

    /** Copie portant les autres dates de la série que cette carte représente (recherche seulement). */
    public AnnouncementSearchResponse withOtherDates(List<SeriesDateResponse> otherDates) {
        return new AnnouncementSearchResponse(
                id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, traveler, description, acceptedContentTypes, refusedTypes,
                acceptedPaymentMethods, capacityUnit, createdAt, updatedAt, pricingMode, priceGridItems,
                handoverDeadline, isFavorite, urgent, currency, negotiable, availablePaymentMethods,
                convertedPricePerKg, convertedCurrency, pricePerKgDisplayConverted, uniqueViewerCount,
                departureTimezone, maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display,
                likeCount, likedByMe, carrier, carrierState, otherDates);
    }
}
