package com.yadony.api.matching.dto;

import com.yadony.api.payments.cash.PaymentMethod;
import com.fasterxml.jackson.annotation.JsonFormat;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.FutureOrPresent;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@KgCapacityRequiredUnlessPricedPerM3
public record AnnouncementRequest(
        @NotBlank(message = "{validation.trip.departure-city.required}")
        String departureCity,

        @NotBlank(message = "{validation.trip.arrival-city.required}")
        String arrivalCity,

        @NotNull(message = "{validation.trip.departure-date.required}")
        @FutureOrPresent(message = "{validation.trip.departure-date.past}")
        LocalDate departureDate,

        @NotNull(message = "{validation.trip.departure-time.required}")
        @JsonFormat(pattern = "HH:mm")
        LocalTime departureTime,

        @JsonFormat(pattern = "HH:mm")
        LocalTime arrivalTime,

        @Valid @NotNull(message = "{validation.trip.pickup-address.required}")
        AddressDto pickupAddress,

        @Valid @NotNull(message = "{validation.trip.delivery-address.required}")
        AddressDto deliveryAddress,

        // Obligatoire sauf pour un trajet bateau au m³ (pricePerM3 renseigné), qui n'a pas de kilos :
        // contrôle porté par @KgCapacityRequiredUnlessPricedPerM3 (même violation « availableKg »).
        @DecimalMin(value = "1.0", message = "{validation.trip.available-kg.min}")
        // Maximum technique (NUMERIC(8,2), V380) ; le plafond par mode est au service (WeightLimits).
        @DecimalMax(value = "999999.99", message = "{validation.trip.available-kg.max}")
        BigDecimal availableKg,

        // Nullable en mode MIXED (grille seule) ; validé côté service si mode KG
        @DecimalMin(value = "0.0", message = "{validation.trip.price.negative}")
        BigDecimal pricePerKg,

        @NotNull(message = "{validation.trip.transport-mode.required}")
        com.yadony.api.matching.TransportMode transportMode,

        @Size(max = 500, message = "{validation.trip.note.max}")
        String description,

        List<String> acceptedContentTypes,

        List<String> refusedTypes,

        Set<PaymentMethod> acceptedPaymentMethods,

        com.yadony.api.matching.CapacityUnit capacityUnit,

        com.yadony.api.matching.PricingMode pricingMode,

        @Size(max = 2, message = "{validation.trip.departure-country.size}")
        String departureCountryCode,

        @Size(max = 2, message = "{validation.trip.arrival-country.size}")
        String arrivalCountryCode,

        // Date limite de dépôt — obligatoire (validée dans AnnouncementService).
        // Pas de @JsonFormat : reçoit un ISO-8601 (ex "2026-06-14T18:00:00.000Z").
        LocalDateTime handoverDeadline,

        // Brouillon : si true, l'annonce est créée en statut DRAFT (skip KYC + limite mensuelle,
        // soumise au quota de brouillons — cf AnnouncementService.createAnnouncement).
        Boolean saveAsDraft,

        // Le voyageur ouvre son trajet aux propositions de prix. Nullable pour les
        // clients pas encore à jour : absent = prix ferme, le comportement historique.
        Boolean negotiable,

        // Devise choisie pour ce trajet (ex "USD"). Optionnel : absent ou vide, le
        // service retombe sur ActiveCurrencyResolver.resolve(travelerId) (portefeuille,
        // sinon pays). Validée contre SupportedCurrency dans AnnouncementService,
        // jamais ici (422 currency-unsupported, pas une 400 Bean Validation).
        // Construit positionnellement dans les tests : voir le constructeur compatible.
        String currency,
        // Date d'arrivée si elle diffère du départ (vol de nuit) ; absente = même jour.
        // Validée par ArrivalRules (FLUTTER-4E).
        LocalDate arrivalDate,
        // Escales d'un trajet en avion (FLUTTER-GE) : 0 direct, 1, 2 = deux ou plus.
        // Optionnel ; validé et ignoré hors avion par TripStops. Absent à la modification =
        // valeur conservée (client antérieur).
        Integer stopsCount,
        // Taille maximale d'un colis (S, M, L, XL), route (voiture, bus) seulement : facultative,
        // jamais exigée. Chaîne et non enum : minuscule ou valeur inconnue donnent un 422 avec
        // « violations », pas une erreur de désérialisation.
        // Création : absente = aucune limite. Modification, même règle que stopsCount : ABSENTE
        // (null) = valeur conservée (client antérieur) ; « NONE » = effacer la limite. Passer le
        // trajet à un mode hors route l'efface toujours, et hors route la valeur est ignorée
        // (ParcelFitRules).
        @Pattern(regexp = "NONE|S|M|L|XL", message = "{validation.trip.max-item-size.pattern}")
        String maxItemSize,
        // Poids maximal par colis en kg, route et bateau seulement : facultatif. Création : absent
        // ou 0 = aucune limite. Modification : ABSENT (null) = valeur conservée ; 0 = effacer la
        // limite ; sinon entre 0,5 et 999 999,99. Passer à un mode hors route et bateau l'efface
        // toujours ; hors route et bateau la valeur est ignorée.
        @ClearableMaxParcelWeight
        @DecimalMax(value = "999999.99", message = "{validation.trip.max-parcel-weight.max}")
        BigDecimal maxParcelWeightKg,
        // Bateau (lot 3), facultatifs, ignorés et stockés nuls hors bateau. Fin de la fourchette
        // d'arrivée estimée (arrivalDate = début) : obligatoire en bateau (422 arrival-range-invalid).
        LocalDate arrivalDateMax,
        // Volume proposé en m³ : obligatoire avec un prix au m³ (422 boat-volume-required),
        // facultatif pour un bateau au kilo.
        @DecimalMin(value = "0.1", message = "{validation.trip.volume-capacity.min}")
        @DecimalMax(value = "9999", message = "{validation.trip.volume-capacity.max}")
        BigDecimal volumeCapacityM3,
        // Prix au m³, sans borne haute métier (plafond technique de NUMERIC(10,2)) ; exactement un
        // de pricePerM3 / pricePerKg en bateau (422 boat-price-required).
        @DecimalMin(value = "0.01", message = "{validation.trip.price-per-m3.positive}")
        @DecimalMax(value = "99999999.99", message = "{validation.trip.price-per-m3.max}")
        BigDecimal pricePerM3,
        // Trajet de société : porteur à associer dès la création (membre accepté de l'équipe, KYC vérifié),
        // brouillon compris. Facultatif : absent = pas de porteur. Lu à la création seulement ; ensuite le
        // porteur se change par PUT /announcements/{id}/carrier. Voyage à étapes : le même pour toutes.
        UUID carrierId,
        // Trajet de société : magasin de départ et d'arrivée, facultatifs (un côté suffit). Un magasin choisi
        // remplace l'adresse envoyée pour ce côté (son adresse est copiée). Création : absent = pas de magasin.
        // Modification : absent (null) = côté INCHANGÉ (une ancienne app qui renvoie le trajet sans ces champs ne
        // retire rien) ; pour retirer un magasin, removeDepartureStore / removeArrivalStore. Ignorés drapeau
        // yadony.company.stores.enabled éteint : l'adresse libre fait foi.
        UUID departureStoreId,
        UUID arrivalStoreId,
        // Modification seulement : retrait explicite du magasin de ce côté (absent = false). Avec un identifiant
        // du même côté : 422 store-selection-conflict. Ignorés à la création.
        Boolean removeDepartureStore,
        Boolean removeArrivalStore
) {
    /** Arité d'avant les magasins, conservée pour les appels existants : aucun magasin. */
    public AnnouncementRequest(String departureCity, String arrivalCity, LocalDate departureDate,
                               LocalTime departureTime, LocalTime arrivalTime,
                               AddressDto pickupAddress, AddressDto deliveryAddress,
                               BigDecimal availableKg, BigDecimal pricePerKg,
                               com.yadony.api.matching.TransportMode transportMode, String description,
                               List<String> acceptedContentTypes, List<String> refusedTypes,
                               Set<PaymentMethod> acceptedPaymentMethods,
                               com.yadony.api.matching.CapacityUnit capacityUnit,
                               com.yadony.api.matching.PricingMode pricingMode,
                               String departureCountryCode, String arrivalCountryCode,
                               LocalDateTime handoverDeadline, Boolean saveAsDraft,
                               Boolean negotiable, String currency, LocalDate arrivalDate,
                               Integer stopsCount, String maxItemSize, BigDecimal maxParcelWeightKg,
                               LocalDate arrivalDateMax, BigDecimal volumeCapacityM3, BigDecimal pricePerM3,
                               UUID carrierId) {
        this(departureCity, arrivalCity, departureDate, departureTime, arrivalTime, pickupAddress,
                deliveryAddress, availableKg, pricePerKg, transportMode, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, pricingMode,
                departureCountryCode, arrivalCountryCode, handoverDeadline, saveAsDraft, negotiable,
                currency, arrivalDate, stopsCount, maxItemSize, maxParcelWeightKg, arrivalDateMax,
                volumeCapacityM3, pricePerM3, carrierId, null, null, null, null);
    }

    /** Arité d'avant le porteur, conservée pour les appels existants : pas de porteur. */
    public AnnouncementRequest(String departureCity, String arrivalCity, LocalDate departureDate,
                               LocalTime departureTime, LocalTime arrivalTime,
                               AddressDto pickupAddress, AddressDto deliveryAddress,
                               BigDecimal availableKg, BigDecimal pricePerKg,
                               com.yadony.api.matching.TransportMode transportMode, String description,
                               List<String> acceptedContentTypes, List<String> refusedTypes,
                               Set<PaymentMethod> acceptedPaymentMethods,
                               com.yadony.api.matching.CapacityUnit capacityUnit,
                               com.yadony.api.matching.PricingMode pricingMode,
                               String departureCountryCode, String arrivalCountryCode,
                               LocalDateTime handoverDeadline, Boolean saveAsDraft,
                               Boolean negotiable, String currency, LocalDate arrivalDate,
                               Integer stopsCount, String maxItemSize, BigDecimal maxParcelWeightKg,
                               LocalDate arrivalDateMax, BigDecimal volumeCapacityM3, BigDecimal pricePerM3) {
        this(departureCity, arrivalCity, departureDate, departureTime, arrivalTime, pickupAddress,
                deliveryAddress, availableKg, pricePerKg, transportMode, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, pricingMode,
                departureCountryCode, arrivalCountryCode, handoverDeadline, saveAsDraft, negotiable,
                currency, arrivalDate, stopsCount, maxItemSize, maxParcelWeightKg, arrivalDateMax,
                volumeCapacityM3, pricePerM3, null);
    }

    /** Copie portant ce porteur (voyage à étapes : le même porteur pour chaque étape). */
    public AnnouncementRequest withCarrierId(UUID carrierId) {
        return new AnnouncementRequest(departureCity, arrivalCity, departureDate, departureTime, arrivalTime,
                pickupAddress, deliveryAddress, availableKg, pricePerKg, transportMode, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, pricingMode,
                departureCountryCode, arrivalCountryCode, handoverDeadline, saveAsDraft, negotiable,
                currency, arrivalDate, stopsCount, maxItemSize, maxParcelWeightKg, arrivalDateMax,
                volumeCapacityM3, pricePerM3, carrierId, departureStoreId, arrivalStoreId,
                removeDepartureStore, removeArrivalStore);
    }

    /** Arité d'avant le bateau (fourchette, volume, prix au m³), conservée pour les appels existants. */
    public AnnouncementRequest(String departureCity, String arrivalCity, LocalDate departureDate,
                               LocalTime departureTime, LocalTime arrivalTime,
                               AddressDto pickupAddress, AddressDto deliveryAddress,
                               BigDecimal availableKg, BigDecimal pricePerKg,
                               com.yadony.api.matching.TransportMode transportMode, String description,
                               List<String> acceptedContentTypes, List<String> refusedTypes,
                               Set<PaymentMethod> acceptedPaymentMethods,
                               com.yadony.api.matching.CapacityUnit capacityUnit,
                               com.yadony.api.matching.PricingMode pricingMode,
                               String departureCountryCode, String arrivalCountryCode,
                               LocalDateTime handoverDeadline, Boolean saveAsDraft,
                               Boolean negotiable, String currency, LocalDate arrivalDate,
                               Integer stopsCount, String maxItemSize, BigDecimal maxParcelWeightKg) {
        this(departureCity, arrivalCity, departureDate, departureTime, arrivalTime, pickupAddress,
                deliveryAddress, availableKg, pricePerKg, transportMode, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, pricingMode,
                departureCountryCode, arrivalCountryCode, handoverDeadline, saveAsDraft, negotiable,
                currency, arrivalDate, stopsCount, maxItemSize, maxParcelWeightKg, null, null, null);
    }

    /** Arité d'avant la taille et le poids maximaux, conservée pour les appels existants. */
    public AnnouncementRequest(String departureCity, String arrivalCity, LocalDate departureDate,
                               LocalTime departureTime, LocalTime arrivalTime,
                               AddressDto pickupAddress, AddressDto deliveryAddress,
                               BigDecimal availableKg, BigDecimal pricePerKg,
                               com.yadony.api.matching.TransportMode transportMode, String description,
                               List<String> acceptedContentTypes, List<String> refusedTypes,
                               Set<PaymentMethod> acceptedPaymentMethods,
                               com.yadony.api.matching.CapacityUnit capacityUnit,
                               com.yadony.api.matching.PricingMode pricingMode,
                               String departureCountryCode, String arrivalCountryCode,
                               LocalDateTime handoverDeadline, Boolean saveAsDraft,
                               Boolean negotiable, String currency, LocalDate arrivalDate,
                               Integer stopsCount) {
        this(departureCity, arrivalCity, departureDate, departureTime, arrivalTime, pickupAddress,
                deliveryAddress, availableKg, pricePerKg, transportMode, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, pricingMode,
                departureCountryCode, arrivalCountryCode, handoverDeadline, saveAsDraft, negotiable,
                currency, arrivalDate, stopsCount, null, null);
    }

    /** Arité sans escales, conservée pour les appels existants. */
    public AnnouncementRequest(String departureCity, String arrivalCity, LocalDate departureDate,
                               LocalTime departureTime, LocalTime arrivalTime,
                               AddressDto pickupAddress, AddressDto deliveryAddress,
                               BigDecimal availableKg, BigDecimal pricePerKg,
                               com.yadony.api.matching.TransportMode transportMode, String description,
                               List<String> acceptedContentTypes, List<String> refusedTypes,
                               Set<PaymentMethod> acceptedPaymentMethods,
                               com.yadony.api.matching.CapacityUnit capacityUnit,
                               com.yadony.api.matching.PricingMode pricingMode,
                               String departureCountryCode, String arrivalCountryCode,
                               LocalDateTime handoverDeadline, Boolean saveAsDraft,
                               Boolean negotiable, String currency, LocalDate arrivalDate) {
        this(departureCity, arrivalCity, departureDate, departureTime, arrivalTime, pickupAddress,
                deliveryAddress, availableKg, pricePerKg, transportMode, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, pricingMode,
                departureCountryCode, arrivalCountryCode, handoverDeadline, saveAsDraft, negotiable,
                currency, arrivalDate, null, null, null);
    }

    /** Arité historique (sans date d'arrivée), conservée pour les appels existants. */
    public AnnouncementRequest(String departureCity, String arrivalCity, LocalDate departureDate,
                               LocalTime departureTime, LocalTime arrivalTime,
                               AddressDto pickupAddress, AddressDto deliveryAddress,
                               BigDecimal availableKg, BigDecimal pricePerKg,
                               com.yadony.api.matching.TransportMode transportMode, String description,
                               List<String> acceptedContentTypes, List<String> refusedTypes,
                               Set<PaymentMethod> acceptedPaymentMethods,
                               com.yadony.api.matching.CapacityUnit capacityUnit,
                               com.yadony.api.matching.PricingMode pricingMode,
                               String departureCountryCode, String arrivalCountryCode,
                               LocalDateTime handoverDeadline, Boolean saveAsDraft,
                               Boolean negotiable, String currency) {
        this(departureCity, arrivalCity, departureDate, departureTime, arrivalTime, pickupAddress,
                deliveryAddress, availableKg, pricePerKg, transportMode, description,
                acceptedContentTypes, refusedTypes, acceptedPaymentMethods, capacityUnit, pricingMode,
                departureCountryCode, arrivalCountryCode, handoverDeadline, saveAsDraft, negotiable,
                currency, null, null, null, null);
    }

    public boolean isDraft() {
        return Boolean.TRUE.equals(saveAsDraft);
    }

    public boolean isRemoveDepartureStore() {
        return Boolean.TRUE.equals(removeDepartureStore);
    }

    public boolean isRemoveArrivalStore() {
        return Boolean.TRUE.equals(removeArrivalStore);
    }

    public boolean isNegotiable() {
        return Boolean.TRUE.equals(negotiable);
    }
}
