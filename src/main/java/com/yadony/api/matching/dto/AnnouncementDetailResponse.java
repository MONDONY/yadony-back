package com.yadony.api.matching.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.yadony.api.matching.TravelerPayoutNetworksPort.PayoutNetwork;
import com.yadony.api.payments.cash.PaymentMethod;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public record AnnouncementDetailResponse(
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
        long confirmedParcelCount,
        TravelerProfileDto traveler,
        String description,
        List<String> acceptedContentTypes,
        List<String> refusedTypes,
        List<String> acceptedPaymentMethods,
        com.yadony.api.matching.CapacityUnit capacityUnit,
        boolean cashAccepted,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        com.yadony.api.matching.PricingMode pricingMode,
        List<AnnouncementPriceGridItemResponse> priceGridItems,
        BigDecimal reservedKg,
        boolean surplusEligible,
        boolean surplusPublished,
        LocalDateTime handoverDeadline,
        String currency,
        String arrivalInstructions,
        /** Le voyageur accepte les propositions de prix : c'est ce drapeau qui autorise
         *  l'expéditeur à ouvrir un fil via {@code POST /announcements/{id}/bids/negotiation}
         *  (sinon 422 {@code announcement-not-negotiable}). */
        boolean negotiable,
        /** Moyens de paiement effectivement disponibles pour ce trajet : carte si le voyageur
         *  a un compte Stripe Connect actif ET que la devise l'autorise, espèces toujours.
         *  Calculé côté serveur (voir AnnouncementPaymentRails) pour que le front n'ait pas à
         *  rejouer la règle. */
        Set<PaymentMethod> availablePaymentMethods,
        /**
         * Équivalent ESTIMÉ de {@code pricePerKg} (net voyageur) dans la devise active
         * du lecteur, au taux courant. {@code null} pour un invité (le net lui est déjà
         * masqué), sans prix au kilo, ou quand le lecteur lit déjà dans la devise de
         * l'annonce. Repère de lecture — le montant échangé reste dans la devise de
         * l'annonce.
         */
        BigDecimal convertedPricePerKg,
        /** Équivalent ESTIMÉ de {@code pricePerKgDisplay} (brut expéditeur), servi à tous. */
        BigDecimal pricePerKgDisplayConverted,
        /** Devise cible des équivalents convertis : celle du lecteur. */
        String convertedCurrency,
        /** Reports encore possibles pour ce trajet (vol annulé, voyage repoussé), sur
         *  {@link com.yadony.api.matching.TripRescheduleRules#MAX_RESCHEDULES}. Servi au seul
         *  voyageur propriétaire ; null (donc absent du JSON) pour tout autre lecteur. */
        Integer remainingReschedules,
        /** Code pays ISO-2 du départ, lu par l'édition du trajet pour le renvoyer tel quel
         *  (FLUTTER-EH : sans lui, chaque modification effaçait le pays en base). */
        String departureCountryCode,
        /** Code pays ISO-2 de l'arrivée, même usage que {@link #departureCountryCode}. */
        String arrivalCountryCode,
        /**
         * La devise du trajet peut encore être changée par {@code PUT /announcements/{id}}
         * (champ {@code currency}) : aucune demande, offre ni négociation vivante dessus
         * (FLUTTER-KV). Servi au seul voyageur propriétaire ; null (donc absent du JSON) pour
         * tout autre lecteur.
         */
        Boolean currencyEditable,
        /**
         * Réseaux mobile money où le voyageur reçoit ses versements dans la devise du trajet
         * ({@code code}, {@code label}, {@code brand}, {@code country}), le plus ancien compte
         * d'abord. Vide, jamais null, quand le mobile money n'est pas offert sur ce trajet. Jamais
         * de numéro.
         */
        List<PayoutNetwork> acceptedMobileMoneyNetworks,
        /**
         * Fuseau IANA de la ville de départ (ex. « Europe/Paris »), YADONY-FLUTTER-PROD-1R.
         * Les dates/heures {@code LocalDateTime} (dont {@code handoverDeadline}) sont en UTC :
         * le client s'en sert pour les afficher à l'heure de la ville de départ. Champ ajouté,
         * optionnel pour les anciens clients.
         */
        String departureTimezone,
        /**
         * Colis que le voyageur a en sa possession (remis, en transit, arrivés) : nombre, kilos et
         * net estimé. Servi au seul voyageur propriétaire, et seulement s'il en a au moins un ;
         * null (donc absent du JSON) sinon. Champ ajouté, optionnel pour les anciens clients.
         */
        ParcelsSummary parcelsSummary,
        /**
         * Suivi approximatif : la fenêtre d'envoi de position est ouverte maintenant pour ce trajet
         * (30 min avant le départ, au moins un colis pris en charge), même règle que
         * {@code trackingActive} de la liste « Mes trajets ». Servi au seul voyageur propriétaire
         * (true ou false) ; null (donc absent du JSON) pour tout autre lecteur et pour un invité ;
         * jamais de position, juste le booléen. Champ ajouté, optionnel pour les anciens clients
         * (absent = false).
         */
        Boolean trackingActive,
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
        /** Dernier retard annoncé par le voyageur (ses dates, son motif, son message libre). Servi au seul
         *  voyageur propriétaire ; null pour tout autre lecteur et pour un invité (le message libre ne
         *  sort pas du fil du colis). Toujours sérialisé (null explicite), champ ajouté. */
        @JsonInclude(JsonInclude.Include.ALWAYS) TripDelayInfo latestTripDelay,
        /** Trajet caché par le voyageur : absent de la recherche, statut inchangé. false par défaut. */
        boolean hidden,
        /** Trajet de société : son porteur, dès qu'il est associé (jamais de numéro de téléphone) ; absent sinon. */
        com.yadony.api.company.dto.CarrierView carrier,
        /** Trajet de société : {@code ASSIGNED}, {@code PENDING} (« voyageur à confirmer ») ou
         *  {@code COMPANY_FALLBACK} (la société est le voyageur) ; absent pour un trajet ordinaire. */
        String carrierState,
        /** Trajet de société : magasin de départ (nom, adresse, horaires, ouvert ou fermé), JAMAIS de téléphone ;
         *  absent sans magasin ou drapeau {@code yadony.company.stores.enabled} éteint. */
        com.yadony.api.company.dto.StoreView departureStore,
        /** Trajet de société : magasin d'arrivée, mêmes règles que {@code departureStore}. */
        com.yadony.api.company.dto.StoreView arrivalStore,
        /** Colis hors Yadony du trajet (ni annulés ni rendus à l'expéditeur) : leur nombre. Servi à l'équipe du
         *  trajet seulement, et drapeau {@code yadony.external-parcels.enabled} allumé ; absent du JSON sinon. */
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer externalParcelCount,
        /** Colis hors Yadony du trajet (mêmes colis que {@link #externalParcelCount}) : leurs kilos, mêmes règles. */
        @JsonInclude(JsonInclude.Include.NON_NULL) BigDecimal externalParcelKg
) {
    public AnnouncementDetailResponse {
        acceptedMobileMoneyNetworks = acceptedMobileMoneyNetworks == null ? List.of() : acceptedMobileMoneyNetworks;
    }

    /** Arité d'avant les colis hors Yadony : compteurs absents (appelants qui ne les calculent pas). */
    public AnnouncementDetailResponse(
            UUID id, UUID travelerId, String departureCity, String arrivalCity, LocalDate departureDate,
            LocalTime departureTime, LocalTime arrivalTime, LocalDate arrivalDate,
            AddressDto pickupAddress, AddressDto deliveryAddress, BigDecimal availableKg, BigDecimal totalKg,
            BigDecimal pricePerKg, BigDecimal pricePerKgDisplay,
            com.yadony.api.matching.TransportMode transportMode, Integer stopsCount, String status,
            long bidsCount, long confirmedParcelCount, TravelerProfileDto traveler, String description,
            List<String> acceptedContentTypes, List<String> refusedTypes, List<String> acceptedPaymentMethods,
            com.yadony.api.matching.CapacityUnit capacityUnit, boolean cashAccepted,
            LocalDateTime createdAt, LocalDateTime updatedAt, com.yadony.api.matching.PricingMode pricingMode,
            List<AnnouncementPriceGridItemResponse> priceGridItems, BigDecimal reservedKg,
            boolean surplusEligible, boolean surplusPublished, LocalDateTime handoverDeadline,
            String currency, String arrivalInstructions, boolean negotiable,
            Set<PaymentMethod> availablePaymentMethods, BigDecimal convertedPricePerKg,
            BigDecimal pricePerKgDisplayConverted, String convertedCurrency, Integer remainingReschedules,
            String departureCountryCode, String arrivalCountryCode, Boolean currencyEditable,
            List<PayoutNetwork> acceptedMobileMoneyNetworks, String departureTimezone,
            ParcelsSummary parcelsSummary, Boolean trackingActive, String maxItemSize, BigDecimal maxParcelWeightKg,
            LocalDate arrivalDateMax, BigDecimal volumeCapacityM3, BigDecimal availableVolumeM3,
            BigDecimal pricePerM3, BigDecimal pricePerM3Display, TripDelayInfo latestTripDelay, boolean hidden,
            com.yadony.api.company.dto.CarrierView carrier, String carrierState,
            com.yadony.api.company.dto.StoreView departureStore, com.yadony.api.company.dto.StoreView arrivalStore) {
        this(id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, confirmedParcelCount, traveler, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, cashAccepted,
                createdAt, updatedAt, pricingMode, priceGridItems, reservedKg, surplusEligible,
                surplusPublished, handoverDeadline, currency, arrivalInstructions, negotiable,
                availablePaymentMethods, convertedPricePerKg, pricePerKgDisplayConverted, convertedCurrency,
                remainingReschedules, departureCountryCode, arrivalCountryCode, currencyEditable,
                acceptedMobileMoneyNetworks, departureTimezone, parcelsSummary, trackingActive,
                maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display,
                latestTripDelay, hidden, carrier, carrierState, departureStore, arrivalStore, null, null);
    }

    /** Arité d'avant les magasins : trajet sans magasin. */
    public AnnouncementDetailResponse(
            UUID id, UUID travelerId, String departureCity, String arrivalCity, LocalDate departureDate,
            LocalTime departureTime, LocalTime arrivalTime, LocalDate arrivalDate,
            AddressDto pickupAddress, AddressDto deliveryAddress, BigDecimal availableKg, BigDecimal totalKg,
            BigDecimal pricePerKg, BigDecimal pricePerKgDisplay,
            com.yadony.api.matching.TransportMode transportMode, Integer stopsCount, String status,
            long bidsCount, long confirmedParcelCount, TravelerProfileDto traveler, String description,
            List<String> acceptedContentTypes, List<String> refusedTypes, List<String> acceptedPaymentMethods,
            com.yadony.api.matching.CapacityUnit capacityUnit, boolean cashAccepted,
            LocalDateTime createdAt, LocalDateTime updatedAt, com.yadony.api.matching.PricingMode pricingMode,
            List<AnnouncementPriceGridItemResponse> priceGridItems, BigDecimal reservedKg,
            boolean surplusEligible, boolean surplusPublished, LocalDateTime handoverDeadline,
            String currency, String arrivalInstructions, boolean negotiable,
            Set<PaymentMethod> availablePaymentMethods, BigDecimal convertedPricePerKg,
            BigDecimal pricePerKgDisplayConverted, String convertedCurrency, Integer remainingReschedules,
            String departureCountryCode, String arrivalCountryCode, Boolean currencyEditable,
            List<PayoutNetwork> acceptedMobileMoneyNetworks, String departureTimezone,
            ParcelsSummary parcelsSummary, Boolean trackingActive, String maxItemSize, BigDecimal maxParcelWeightKg,
            LocalDate arrivalDateMax, BigDecimal volumeCapacityM3, BigDecimal availableVolumeM3,
            BigDecimal pricePerM3, BigDecimal pricePerM3Display, TripDelayInfo latestTripDelay, boolean hidden,
            com.yadony.api.company.dto.CarrierView carrier, String carrierState) {
        this(id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, confirmedParcelCount, traveler, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, cashAccepted,
                createdAt, updatedAt, pricingMode, priceGridItems, reservedKg, surplusEligible,
                surplusPublished, handoverDeadline, currency, arrivalInstructions, negotiable,
                availablePaymentMethods, convertedPricePerKg, pricePerKgDisplayConverted, convertedCurrency,
                remainingReschedules, departureCountryCode, arrivalCountryCode, currencyEditable,
                acceptedMobileMoneyNetworks, departureTimezone, parcelsSummary, trackingActive,
                maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display,
                latestTripDelay, hidden, carrier, carrierState, null, null);
    }

    /** Arité d'avant le porteur : trajet sans porteur ni état. */
    public AnnouncementDetailResponse(
            UUID id, UUID travelerId, String departureCity, String arrivalCity, LocalDate departureDate,
            LocalTime departureTime, LocalTime arrivalTime, LocalDate arrivalDate,
            AddressDto pickupAddress, AddressDto deliveryAddress, BigDecimal availableKg, BigDecimal totalKg,
            BigDecimal pricePerKg, BigDecimal pricePerKgDisplay,
            com.yadony.api.matching.TransportMode transportMode, Integer stopsCount, String status,
            long bidsCount, long confirmedParcelCount, TravelerProfileDto traveler, String description,
            List<String> acceptedContentTypes, List<String> refusedTypes, List<String> acceptedPaymentMethods,
            com.yadony.api.matching.CapacityUnit capacityUnit, boolean cashAccepted,
            LocalDateTime createdAt, LocalDateTime updatedAt, com.yadony.api.matching.PricingMode pricingMode,
            List<AnnouncementPriceGridItemResponse> priceGridItems, BigDecimal reservedKg,
            boolean surplusEligible, boolean surplusPublished, LocalDateTime handoverDeadline,
            String currency, String arrivalInstructions, boolean negotiable,
            Set<PaymentMethod> availablePaymentMethods, BigDecimal convertedPricePerKg,
            BigDecimal pricePerKgDisplayConverted, String convertedCurrency, Integer remainingReschedules,
            String departureCountryCode, String arrivalCountryCode, Boolean currencyEditable,
            List<PayoutNetwork> acceptedMobileMoneyNetworks, String departureTimezone,
            ParcelsSummary parcelsSummary, Boolean trackingActive, String maxItemSize, BigDecimal maxParcelWeightKg,
            LocalDate arrivalDateMax, BigDecimal volumeCapacityM3, BigDecimal availableVolumeM3,
            BigDecimal pricePerM3, BigDecimal pricePerM3Display, TripDelayInfo latestTripDelay, boolean hidden) {
        this(id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, confirmedParcelCount, traveler, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, cashAccepted,
                createdAt, updatedAt, pricingMode, priceGridItems, reservedKg, surplusEligible,
                surplusPublished, handoverDeadline, currency, arrivalInstructions, negotiable,
                availablePaymentMethods, convertedPricePerKg, pricePerKgDisplayConverted, convertedCurrency,
                remainingReschedules, departureCountryCode, arrivalCountryCode, currencyEditable,
                acceptedMobileMoneyNetworks, departureTimezone, parcelsSummary, trackingActive,
                maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display,
                latestTripDelay, hidden, null, null);
    }

    /** Arité d'avant le champ {@code hidden} : trajet visible. */
    public AnnouncementDetailResponse(
            UUID id,
            UUID travelerId,
            String departureCity,
            String arrivalCity,
            LocalDate departureDate,
            LocalTime departureTime,
            LocalTime arrivalTime,
            LocalDate arrivalDate,
            AddressDto pickupAddress,
            AddressDto deliveryAddress,
            BigDecimal availableKg,
            BigDecimal totalKg,
            BigDecimal pricePerKg,
            BigDecimal pricePerKgDisplay,
            com.yadony.api.matching.TransportMode transportMode,
            Integer stopsCount,
            String status,
            long bidsCount,
            long confirmedParcelCount,
            TravelerProfileDto traveler,
            String description,
            List<String> acceptedContentTypes,
            List<String> refusedTypes,
            List<String> acceptedPaymentMethods,
            com.yadony.api.matching.CapacityUnit capacityUnit,
            boolean cashAccepted,
            LocalDateTime createdAt,
            LocalDateTime updatedAt,
            com.yadony.api.matching.PricingMode pricingMode,
            List<AnnouncementPriceGridItemResponse> priceGridItems,
            BigDecimal reservedKg,
            boolean surplusEligible,
            boolean surplusPublished,
            LocalDateTime handoverDeadline,
            String currency,
            String arrivalInstructions,
            boolean negotiable,
            Set<PaymentMethod> availablePaymentMethods,
            BigDecimal convertedPricePerKg,
            BigDecimal pricePerKgDisplayConverted,
            String convertedCurrency,
            Integer remainingReschedules,
            String departureCountryCode,
            String arrivalCountryCode,
            Boolean currencyEditable,
            List<PayoutNetwork> acceptedMobileMoneyNetworks,
            String departureTimezone,
            ParcelsSummary parcelsSummary,
            Boolean trackingActive,
            String maxItemSize,
            BigDecimal maxParcelWeightKg,
            LocalDate arrivalDateMax,
            BigDecimal volumeCapacityM3,
            BigDecimal availableVolumeM3,
            BigDecimal pricePerM3,
            BigDecimal pricePerM3Display,
            TripDelayInfo latestTripDelay) {
        this(id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate, pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay, transportMode, stopsCount, status, bidsCount, confirmedParcelCount, traveler, description, acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, cashAccepted, createdAt, updatedAt, pricingMode, priceGridItems, reservedKg, surplusEligible, surplusPublished, handoverDeadline, currency, arrivalInstructions, negotiable, availablePaymentMethods, convertedPricePerKg, pricePerKgDisplayConverted, convertedCurrency, remainingReschedules, departureCountryCode, arrivalCountryCode, currencyEditable, acceptedMobileMoneyNetworks, departureTimezone, parcelsSummary, trackingActive, maxItemSize, maxParcelWeightKg, arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display, latestTripDelay, false);
    }

    /** Arité d'avant le bateau : champs bateau nuls (appelants qui ne les calculent pas). */
    public AnnouncementDetailResponse(
            UUID id, UUID travelerId, String departureCity, String arrivalCity, LocalDate departureDate,
            LocalTime departureTime, LocalTime arrivalTime, LocalDate arrivalDate,
            AddressDto pickupAddress, AddressDto deliveryAddress, BigDecimal availableKg, BigDecimal totalKg,
            BigDecimal pricePerKg, BigDecimal pricePerKgDisplay,
            com.yadony.api.matching.TransportMode transportMode, Integer stopsCount, String status,
            long bidsCount, long confirmedParcelCount, TravelerProfileDto traveler, String description,
            List<String> acceptedContentTypes, List<String> refusedTypes, List<String> acceptedPaymentMethods,
            com.yadony.api.matching.CapacityUnit capacityUnit, boolean cashAccepted,
            LocalDateTime createdAt, LocalDateTime updatedAt, com.yadony.api.matching.PricingMode pricingMode,
            List<AnnouncementPriceGridItemResponse> priceGridItems, BigDecimal reservedKg,
            boolean surplusEligible, boolean surplusPublished, LocalDateTime handoverDeadline,
            String currency, String arrivalInstructions, boolean negotiable,
            Set<PaymentMethod> availablePaymentMethods, BigDecimal convertedPricePerKg,
            BigDecimal pricePerKgDisplayConverted, String convertedCurrency, Integer remainingReschedules,
            String departureCountryCode, String arrivalCountryCode, Boolean currencyEditable,
            List<PayoutNetwork> acceptedMobileMoneyNetworks, String departureTimezone,
            ParcelsSummary parcelsSummary, Boolean trackingActive, String maxItemSize, BigDecimal maxParcelWeightKg) {
        this(id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, confirmedParcelCount, traveler, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, cashAccepted,
                createdAt, updatedAt, pricingMode, priceGridItems, reservedKg, surplusEligible,
                surplusPublished, handoverDeadline, currency, arrivalInstructions, negotiable,
                availablePaymentMethods, convertedPricePerKg, pricePerKgDisplayConverted, convertedCurrency,
                remainingReschedules, departureCountryCode, arrivalCountryCode, currencyEditable,
                acceptedMobileMoneyNetworks, departureTimezone, parcelsSummary, trackingActive,
                maxItemSize, maxParcelWeightKg, null, null, null, null, null, null);
    }

    /** Sans {@code parcelsSummary} (null) : appelants qui ne le calculent pas. */
    public AnnouncementDetailResponse(
            UUID id, UUID travelerId, String departureCity, String arrivalCity, LocalDate departureDate,
            LocalTime departureTime, LocalTime arrivalTime, LocalDate arrivalDate,
            AddressDto pickupAddress, AddressDto deliveryAddress, BigDecimal availableKg, BigDecimal totalKg,
            BigDecimal pricePerKg, BigDecimal pricePerKgDisplay,
            com.yadony.api.matching.TransportMode transportMode, Integer stopsCount, String status,
            long bidsCount, long confirmedParcelCount, TravelerProfileDto traveler, String description,
            List<String> acceptedContentTypes, List<String> refusedTypes, List<String> acceptedPaymentMethods,
            com.yadony.api.matching.CapacityUnit capacityUnit, boolean cashAccepted,
            LocalDateTime createdAt, LocalDateTime updatedAt, com.yadony.api.matching.PricingMode pricingMode,
            List<AnnouncementPriceGridItemResponse> priceGridItems, BigDecimal reservedKg,
            boolean surplusEligible, boolean surplusPublished, LocalDateTime handoverDeadline,
            String currency, String arrivalInstructions, boolean negotiable,
            Set<PaymentMethod> availablePaymentMethods, BigDecimal convertedPricePerKg,
            BigDecimal pricePerKgDisplayConverted, String convertedCurrency, Integer remainingReschedules,
            String departureCountryCode, String arrivalCountryCode, Boolean currencyEditable,
            List<PayoutNetwork> acceptedMobileMoneyNetworks, String departureTimezone) {
        this(id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, confirmedParcelCount, traveler, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, cashAccepted,
                createdAt, updatedAt, pricingMode, priceGridItems, reservedKg, surplusEligible,
                surplusPublished, handoverDeadline, currency, arrivalInstructions, negotiable,
                availablePaymentMethods, convertedPricePerKg, pricePerKgDisplayConverted, convertedCurrency,
                remainingReschedules, departureCountryCode, arrivalCountryCode, currencyEditable,
                acceptedMobileMoneyNetworks, departureTimezone, null, null, null, null);
    }

    /** Sans {@code acceptedMobileMoneyNetworks} (liste vide) : appelants qui ne le calculent pas. */
    public AnnouncementDetailResponse(
            UUID id, UUID travelerId, String departureCity, String arrivalCity, LocalDate departureDate,
            LocalTime departureTime, LocalTime arrivalTime, LocalDate arrivalDate,
            AddressDto pickupAddress, AddressDto deliveryAddress, BigDecimal availableKg, BigDecimal totalKg,
            BigDecimal pricePerKg, BigDecimal pricePerKgDisplay,
            com.yadony.api.matching.TransportMode transportMode, Integer stopsCount, String status,
            long bidsCount, long confirmedParcelCount, TravelerProfileDto traveler, String description,
            List<String> acceptedContentTypes, List<String> refusedTypes, List<String> acceptedPaymentMethods,
            com.yadony.api.matching.CapacityUnit capacityUnit, boolean cashAccepted,
            LocalDateTime createdAt, LocalDateTime updatedAt, com.yadony.api.matching.PricingMode pricingMode,
            List<AnnouncementPriceGridItemResponse> priceGridItems, BigDecimal reservedKg,
            boolean surplusEligible, boolean surplusPublished, LocalDateTime handoverDeadline,
            String currency, String arrivalInstructions, boolean negotiable,
            Set<PaymentMethod> availablePaymentMethods, BigDecimal convertedPricePerKg,
            BigDecimal pricePerKgDisplayConverted, String convertedCurrency, Integer remainingReschedules,
            String departureCountryCode, String arrivalCountryCode, Boolean currencyEditable) {
        this(id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, confirmedParcelCount, traveler, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, cashAccepted,
                createdAt, updatedAt, pricingMode, priceGridItems, reservedKg, surplusEligible,
                surplusPublished, handoverDeadline, currency, arrivalInstructions, negotiable,
                availablePaymentMethods, convertedPricePerKg, pricePerKgDisplayConverted, convertedCurrency,
                remainingReschedules, departureCountryCode, arrivalCountryCode, currencyEditable, List.of(), null, null, null, null, null);
    }

    /** Ancienne arité, sans {@code currencyEditable} (null) : appelants qui ne le calculent pas. */
    public AnnouncementDetailResponse(
            UUID id, UUID travelerId, String departureCity, String arrivalCity, LocalDate departureDate,
            LocalTime departureTime, LocalTime arrivalTime, LocalDate arrivalDate,
            AddressDto pickupAddress, AddressDto deliveryAddress, BigDecimal availableKg, BigDecimal totalKg,
            BigDecimal pricePerKg, BigDecimal pricePerKgDisplay,
            com.yadony.api.matching.TransportMode transportMode, Integer stopsCount, String status,
            long bidsCount, long confirmedParcelCount, TravelerProfileDto traveler, String description,
            List<String> acceptedContentTypes, List<String> refusedTypes, List<String> acceptedPaymentMethods,
            com.yadony.api.matching.CapacityUnit capacityUnit, boolean cashAccepted,
            LocalDateTime createdAt, LocalDateTime updatedAt, com.yadony.api.matching.PricingMode pricingMode,
            List<AnnouncementPriceGridItemResponse> priceGridItems, BigDecimal reservedKg,
            boolean surplusEligible, boolean surplusPublished, LocalDateTime handoverDeadline,
            String currency, String arrivalInstructions, boolean negotiable,
            Set<PaymentMethod> availablePaymentMethods, BigDecimal convertedPricePerKg,
            BigDecimal pricePerKgDisplayConverted, String convertedCurrency, Integer remainingReschedules,
            String departureCountryCode, String arrivalCountryCode) {
        this(id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, confirmedParcelCount, traveler, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, cashAccepted,
                createdAt, updatedAt, pricingMode, priceGridItems, reservedKg, surplusEligible,
                surplusPublished, handoverDeadline, currency, arrivalInstructions, negotiable,
                availablePaymentMethods, convertedPricePerKg, pricePerKgDisplayConverted, convertedCurrency,
                remainingReschedules, departureCountryCode, arrivalCountryCode, null, List.of(), null, null, null, null, null);
    }

    /** Copie portant {@code currencyEditable}, posé pour le seul voyageur propriétaire. */
    public AnnouncementDetailResponse withCurrencyEditable(Boolean currencyEditable) {
        return new AnnouncementDetailResponse(
                id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, confirmedParcelCount, traveler, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, cashAccepted,
                createdAt, updatedAt, pricingMode, priceGridItems, reservedKg, surplusEligible,
                surplusPublished, handoverDeadline, currency, arrivalInstructions, negotiable,
                availablePaymentMethods, convertedPricePerKg, pricePerKgDisplayConverted, convertedCurrency,
                remainingReschedules, departureCountryCode, arrivalCountryCode, currencyEditable,
                acceptedMobileMoneyNetworks, departureTimezone, parcelsSummary, trackingActive, maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display, latestTripDelay, hidden, carrier, carrierState, departureStore, arrivalStore, externalParcelCount, externalParcelKg);
    }

    /** Copie enrichie des équivalents convertis — même pattern que le fil de recherche. */
    public AnnouncementDetailResponse withConvertedPrices(BigDecimal convertedPricePerKg,
                                                          BigDecimal pricePerKgDisplayConverted,
                                                          String convertedCurrency,
                                                          List<AnnouncementPriceGridItemResponse> convertedGridItems) {
        return new AnnouncementDetailResponse(
                id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, confirmedParcelCount, traveler, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, cashAccepted,
                createdAt, updatedAt, pricingMode, convertedGridItems, reservedKg, surplusEligible,
                surplusPublished, handoverDeadline, currency, arrivalInstructions, negotiable,
                availablePaymentMethods, convertedPricePerKg, pricePerKgDisplayConverted, convertedCurrency,
                remainingReschedules, departureCountryCode, arrivalCountryCode, currencyEditable,
                acceptedMobileMoneyNetworks, departureTimezone, parcelsSummary, trackingActive, maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display, latestTripDelay, hidden, carrier, carrierState, departureStore, arrivalStore, externalParcelCount, externalParcelKg);
    }

    /** Copie portant les réseaux mobile money acceptés ; {@code null} devient la liste vide. */
    public AnnouncementDetailResponse withMobileMoneyNetworks(List<PayoutNetwork> networks) {
        return new AnnouncementDetailResponse(
                id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, confirmedParcelCount, traveler, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, cashAccepted,
                createdAt, updatedAt, pricingMode, priceGridItems, reservedKg, surplusEligible,
                surplusPublished, handoverDeadline, currency, arrivalInstructions, negotiable,
                availablePaymentMethods, convertedPricePerKg, pricePerKgDisplayConverted, convertedCurrency,
                remainingReschedules, departureCountryCode, arrivalCountryCode, currencyEditable,
                networks == null ? List.of() : networks, departureTimezone, parcelsSummary, trackingActive, maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display, latestTripDelay, hidden, carrier, carrierState, departureStore, arrivalStore, externalParcelCount, externalParcelKg);
    }

    /** Copie portant le fuseau IANA de la ville de départ (YADONY-FLUTTER-PROD-1R). */
    public AnnouncementDetailResponse withDepartureTimezone(String departureTimezone) {
        return new AnnouncementDetailResponse(
                id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, confirmedParcelCount, traveler, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, cashAccepted,
                createdAt, updatedAt, pricingMode, priceGridItems, reservedKg, surplusEligible,
                surplusPublished, handoverDeadline, currency, arrivalInstructions, negotiable,
                availablePaymentMethods, convertedPricePerKg, pricePerKgDisplayConverted, convertedCurrency,
                remainingReschedules, departureCountryCode, arrivalCountryCode, currencyEditable,
                acceptedMobileMoneyNetworks, departureTimezone, parcelsSummary, trackingActive, maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display, latestTripDelay, hidden, carrier, carrierState, departureStore, arrivalStore, externalParcelCount, externalParcelKg);
    }

    /** Copie portant le résumé des colis en possession, posé pour le seul voyageur propriétaire. */
    public AnnouncementDetailResponse withParcelsSummary(ParcelsSummary parcelsSummary) {
        return new AnnouncementDetailResponse(
                id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, confirmedParcelCount, traveler, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, cashAccepted,
                createdAt, updatedAt, pricingMode, priceGridItems, reservedKg, surplusEligible,
                surplusPublished, handoverDeadline, currency, arrivalInstructions, negotiable,
                availablePaymentMethods, convertedPricePerKg, pricePerKgDisplayConverted, convertedCurrency,
                remainingReschedules, departureCountryCode, arrivalCountryCode, currencyEditable,
                acceptedMobileMoneyNetworks, departureTimezone, parcelsSummary, trackingActive, maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display, latestTripDelay, hidden, carrier, carrierState, departureStore, arrivalStore, externalParcelCount, externalParcelKg);
    }

    /** Copie portant {@code trackingActive}, posé pour le seul voyageur propriétaire. */
    public AnnouncementDetailResponse withTrackingActive(Boolean trackingActive) {
        return new AnnouncementDetailResponse(
                id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, confirmedParcelCount, traveler, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, cashAccepted,
                createdAt, updatedAt, pricingMode, priceGridItems, reservedKg, surplusEligible,
                surplusPublished, handoverDeadline, currency, arrivalInstructions, negotiable,
                availablePaymentMethods, convertedPricePerKg, pricePerKgDisplayConverted, convertedCurrency,
                remainingReschedules, departureCountryCode, arrivalCountryCode, currencyEditable,
                acceptedMobileMoneyNetworks, departureTimezone, parcelsSummary, trackingActive, maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display, latestTripDelay, hidden, carrier, carrierState, departureStore, arrivalStore, externalParcelCount, externalParcelKg);
    }

    /** Copie portant la taille et le poids maximaux par colis du trajet (route, bateau). */
    public AnnouncementDetailResponse withMaxParcelLimits(String maxItemSize, BigDecimal maxParcelWeightKg) {
        return new AnnouncementDetailResponse(
                id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, confirmedParcelCount, traveler, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, cashAccepted,
                createdAt, updatedAt, pricingMode, priceGridItems, reservedKg, surplusEligible,
                surplusPublished, handoverDeadline, currency, arrivalInstructions, negotiable,
                availablePaymentMethods, convertedPricePerKg, pricePerKgDisplayConverted, convertedCurrency,
                remainingReschedules, departureCountryCode, arrivalCountryCode, currencyEditable,
                acceptedMobileMoneyNetworks, departureTimezone, parcelsSummary, trackingActive,
                maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display, latestTripDelay, hidden, carrier, carrierState, departureStore, arrivalStore, externalParcelCount, externalParcelKg);
    }

    /** Copie portant les champs bateau du trajet (fourchette, volume, prix au m³ net et brut). */
    public AnnouncementDetailResponse withBoatFields(LocalDate arrivalDateMax, BigDecimal volumeCapacityM3,
                                                     BigDecimal availableVolumeM3, BigDecimal pricePerM3,
                                                     BigDecimal pricePerM3Display) {
        return new AnnouncementDetailResponse(
                id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, confirmedParcelCount, traveler, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, cashAccepted,
                createdAt, updatedAt, pricingMode, priceGridItems, reservedKg, surplusEligible,
                surplusPublished, handoverDeadline, currency, arrivalInstructions, negotiable,
                availablePaymentMethods, convertedPricePerKg, pricePerKgDisplayConverted, convertedCurrency,
                remainingReschedules, departureCountryCode, arrivalCountryCode, currencyEditable,
                acceptedMobileMoneyNetworks, departureTimezone, parcelsSummary, trackingActive,
                maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display, latestTripDelay, hidden, carrier, carrierState, departureStore, arrivalStore, externalParcelCount, externalParcelKg);
    }

    /** Copie portant le dernier retard annoncé, posé pour le seul voyageur propriétaire. */
    public AnnouncementDetailResponse withLatestTripDelay(TripDelayInfo latestTripDelay) {
        return new AnnouncementDetailResponse(
                id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, confirmedParcelCount, traveler, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, cashAccepted,
                createdAt, updatedAt, pricingMode, priceGridItems, reservedKg, surplusEligible,
                surplusPublished, handoverDeadline, currency, arrivalInstructions, negotiable,
                availablePaymentMethods, convertedPricePerKg, pricePerKgDisplayConverted, convertedCurrency,
                remainingReschedules, departureCountryCode, arrivalCountryCode, currencyEditable,
                acceptedMobileMoneyNetworks, departureTimezone, parcelsSummary, trackingActive,
                maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display, latestTripDelay, hidden, carrier, carrierState, departureStore, arrivalStore, externalParcelCount, externalParcelKg);
    }

    /** Copie portant l'état « caché » du trajet. */
    public AnnouncementDetailResponse withHidden(boolean hidden) {
        return new AnnouncementDetailResponse(
                id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, confirmedParcelCount, traveler, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, cashAccepted,
                createdAt, updatedAt, pricingMode, priceGridItems, reservedKg, surplusEligible,
                surplusPublished, handoverDeadline, currency, arrivalInstructions, negotiable,
                availablePaymentMethods, convertedPricePerKg, pricePerKgDisplayConverted, convertedCurrency,
                remainingReschedules, departureCountryCode, arrivalCountryCode, currencyEditable,
                acceptedMobileMoneyNetworks, departureTimezone, parcelsSummary, trackingActive,
                maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display,
                latestTripDelay, hidden, carrier, carrierState, departureStore, arrivalStore, externalParcelCount, externalParcelKg);
    }

    /** Copie portant le porteur et l'état d'un trajet de société. */
    public AnnouncementDetailResponse withCarrier(com.yadony.api.company.dto.CarrierView carrier, String carrierState) {
        return new AnnouncementDetailResponse(
                id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, confirmedParcelCount, traveler, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, cashAccepted,
                createdAt, updatedAt, pricingMode, priceGridItems, reservedKg, surplusEligible,
                surplusPublished, handoverDeadline, currency, arrivalInstructions, negotiable,
                availablePaymentMethods, convertedPricePerKg, pricePerKgDisplayConverted, convertedCurrency,
                remainingReschedules, departureCountryCode, arrivalCountryCode, currencyEditable,
                acceptedMobileMoneyNetworks, departureTimezone, parcelsSummary, trackingActive,
                maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display,
                latestTripDelay, hidden, carrier, carrierState, departureStore, arrivalStore, externalParcelCount, externalParcelKg);
    }

    /** Copie portant les magasins du trajet (vues sans téléphone). */
    public AnnouncementDetailResponse withStores(com.yadony.api.company.dto.StoreView departureStore,
                                                 com.yadony.api.company.dto.StoreView arrivalStore) {
        return new AnnouncementDetailResponse(
                id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, confirmedParcelCount, traveler, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, cashAccepted,
                createdAt, updatedAt, pricingMode, priceGridItems, reservedKg, surplusEligible,
                surplusPublished, handoverDeadline, currency, arrivalInstructions, negotiable,
                availablePaymentMethods, convertedPricePerKg, pricePerKgDisplayConverted, convertedCurrency,
                remainingReschedules, departureCountryCode, arrivalCountryCode, currencyEditable,
                acceptedMobileMoneyNetworks, departureTimezone, parcelsSummary, trackingActive,
                maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display,
                latestTripDelay, hidden, carrier, carrierState, departureStore, arrivalStore, externalParcelCount, externalParcelKg);
    }

    /** Copie portant les compteurs de colis hors Yadony (équipe du trajet, drapeau allumé). */
    public AnnouncementDetailResponse withExternalParcels(Integer externalParcelCount, BigDecimal externalParcelKg) {
        return new AnnouncementDetailResponse(
                id, travelerId, departureCity, arrivalCity, departureDate, departureTime, arrivalTime, arrivalDate,
                pickupAddress, deliveryAddress, availableKg, totalKg, pricePerKg, pricePerKgDisplay,
                transportMode, stopsCount, status, bidsCount, confirmedParcelCount, traveler, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, cashAccepted,
                createdAt, updatedAt, pricingMode, priceGridItems, reservedKg, surplusEligible,
                surplusPublished, handoverDeadline, currency, arrivalInstructions, negotiable,
                availablePaymentMethods, convertedPricePerKg, pricePerKgDisplayConverted, convertedCurrency,
                remainingReschedules, departureCountryCode, arrivalCountryCode, currencyEditable,
                acceptedMobileMoneyNetworks, departureTimezone, parcelsSummary, trackingActive,
                maxItemSize, maxParcelWeightKg,
                arrivalDateMax, volumeCapacityM3, availableVolumeM3, pricePerM3, pricePerM3Display,
                latestTripDelay, hidden, carrier, carrierState, departureStore, arrivalStore,
                externalParcelCount, externalParcelKg);
    }
}
