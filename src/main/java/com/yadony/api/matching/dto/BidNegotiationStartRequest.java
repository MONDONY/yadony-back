package com.yadony.api.matching.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.List;

/**
 * Première proposition d'un expéditeur sur un trajet négociable.
 *
 * <p>Volontairement distinct de {@code BidRequest} : ce dernier est un record
 * construit positionnellement dans toute la suite de tests, y ajouter des champs
 * casserait des centaines d'appels sans rapport avec la négociation.
 */
public record BidNegotiationStartRequest(
        @DecimalMin(value = "0.1", message = "{validation.bid.weight.min}")
        // Maximum technique (NUMERIC(8,2), V380) : en kilo libre rien d'autre ne borne le poids.
        @DecimalMax(value = "999999.99", message = "{validation.bid.weight.max}")
        BigDecimal weightKg,

        @NotBlank(message = "{validation.bid.description.required}")
        String description,

        @NotBlank(message = "{validation.bid.category.required}")
        @Size(max = 500, message = "{validation.bid.category.max}")
        String contentCategory,

        // Nom + numéro, ou recipientUsername : la règle est vérifiée par le service (BidRecipientDesignation).
        // Longueurs des colonnes bids.recipient_name et recipient_phone (V10) : au-delà, 422, jamais un 500.
        @Size(max = 200, message = "{validation.bid.recipient-name.max}")
        String recipientName,

        // Chiffres, espaces et + . - ( ) : la saisie locale (« 77 123 45 67 ») reste permise, l'app la met au format
        // international ; des lettres ne joindraient jamais le destinataire.
        @Size(max = 30, message = "{validation.bid.recipient-phone.max}")
        @Pattern(regexp = "[0-9+ .()-]*", message = "{validation.bid.recipient-phone.format}")
        String recipientPhone,

        @NotNull(message = "{validation.bid.disclaimer.accepted}")
        Boolean disclaimerSigned,

        String paymentMethod,

        @Pattern(regexp = "^\\+?[1-9]\\d{6,19}$", message = "{validation.phone.e164-expected}")
        String phoneNumber,

        String countryCode,

        @Size(max = 4, message = "{validation.bid.photos.max}")
        List<String> photoKeys,

        @NotNull(message = "{validation.amount.proposed.required}")
        @DecimalMin(value = "0.01", message = "{validation.amount.min-cent}")
        @DecimalMax(value = "1000000", message = "{validation.amount.max-million}")
        BigDecimal proposedTotalEur,

        @Size(max = 10, message = "{validation.bid.custom-items.max}")
        @Valid List<BidCustomItemRequest> customItems,

        @Valid List<BidGridItemRequest> gridItems,

        /** Taille du colis (S, M, L, XL), facultative : absente = acceptée comme avant. */
        @Pattern(regexp = "S|M|L|XL", message = "{validation.request.item-size.pattern}")
        String itemSize,

        /** Dimensions du colis (cm), obligatoires sur un trajet bateau vendu au m³ (mêmes noms que l'offre). */
        @Min(1) @Max(400) Integer lengthCm,
        @Min(1) @Max(400) Integer widthCm,
        @Min(1) @Max(400) Integer heightCm,

        /** Identifiant d'un compte Yadony destinataire : exclusif avec recipientName / recipientPhone. */
        @Size(max = 64) String recipientUsername,

        /**
         * Bloc facultatif : sa présence fait de ce colis un colis achat en ligne (shopping), contrôlé par
         * {@code ShoppingGate#validateCreation} derrière le drapeau {@code yadony.shopping.enabled}. Placé AVANT la
         * valeur du colis et la case douane, qui doivent rester en DERNIER.
         */
        @Valid ShoppingDetailsRequest shopping,

        /**
         * Mot du client pour le voyageur, facultatif : il ouvre la discussion, avec la première proposition
         * (même règle que le texte d'une contre-offre). Absent chez une ancienne app.
         */
        @Size(max = 280, message = "{validation.negotiation.message.max}")
        String message,

        /**
         * Valeur estimée du colis, dans la devise du trajet ; facultative (ancienne app : absente = acceptée).
         * Au-delà de 500 € (équivalent euros), {@code customsRiskAcknowledged} est exigé
         * ({@code CustomsValuePolicy}). Deux décimales au plus : la colonne NUMERIC(14,2) arrondirait 500,004 à
         * 500,00 après un verdict « au-dessus de 500 € ». Ces deux champs doivent rester en DERNIER.
         */
        @DecimalMin(value = "0.01", message = "{validation.amount.min-cent}") @DecimalMax("100000000")
        @Digits(integer = 12, fraction = 2)
        BigDecimal parcelValue,

        /** Case « risque de saisie douanière » cochée ; sans effet à 500 € et moins. */
        Boolean customsRiskAcknowledged
) {
    /** Constructeur de compatibilité (sans bloc achat en ligne) : la forme d'avant le shopping. */
    public BidNegotiationStartRequest(BigDecimal weightKg, String description, String contentCategory,
                                      String recipientName, String recipientPhone, Boolean disclaimerSigned,
                                      String paymentMethod, String phoneNumber, String countryCode,
                                      List<String> photoKeys, BigDecimal proposedTotalEur,
                                      List<BidCustomItemRequest> customItems,
                                      List<BidGridItemRequest> gridItems, String itemSize,
                                      Integer lengthCm, Integer widthCm, Integer heightCm,
                                      String recipientUsername, BigDecimal parcelValue,
                                      Boolean customsRiskAcknowledged) {
        this(weightKg, description, contentCategory, recipientName, recipientPhone, disclaimerSigned,
                paymentMethod, phoneNumber, countryCode, photoKeys, proposedTotalEur, customItems,
                gridItems, itemSize, lengthCm, widthCm, heightCm, recipientUsername, null, null, parcelValue,
                customsRiskAcknowledged);
    }

    /** Constructeur de compatibilité (sans mot pour le voyageur) : la forme d'avant la refonte R3. */
    public BidNegotiationStartRequest(BigDecimal weightKg, String description, String contentCategory,
                                      String recipientName, String recipientPhone, Boolean disclaimerSigned,
                                      String paymentMethod, String phoneNumber, String countryCode,
                                      List<String> photoKeys, BigDecimal proposedTotalEur,
                                      List<BidCustomItemRequest> customItems,
                                      List<BidGridItemRequest> gridItems, String itemSize,
                                      Integer lengthCm, Integer widthCm, Integer heightCm,
                                      String recipientUsername, ShoppingDetailsRequest shopping,
                                      BigDecimal parcelValue, Boolean customsRiskAcknowledged) {
        this(weightKg, description, contentCategory, recipientName, recipientPhone, disclaimerSigned,
                paymentMethod, phoneNumber, countryCode, photoKeys, proposedTotalEur, customItems,
                gridItems, itemSize, lengthCm, widthCm, heightCm, recipientUsername, shopping, null, parcelValue,
                customsRiskAcknowledged);
    }

    /** Mot du client, sans blancs autour ; {@code null} s'il n'a rien écrit. */
    public String openingWords() {
        return message == null || message.isBlank() ? null : message.strip();
    }

    /** Constructeur de compatibilité (sans valeur du colis) : la forme d'avant la signature douane. */
    public BidNegotiationStartRequest(BigDecimal weightKg, String description, String contentCategory,
                                      String recipientName, String recipientPhone, Boolean disclaimerSigned,
                                      String paymentMethod, String phoneNumber, String countryCode,
                                      List<String> photoKeys, BigDecimal proposedTotalEur,
                                      List<BidCustomItemRequest> customItems,
                                      List<BidGridItemRequest> gridItems, String itemSize,
                                      Integer lengthCm, Integer widthCm, Integer heightCm,
                                      String recipientUsername) {
        this(weightKg, description, contentCategory, recipientName, recipientPhone, disclaimerSigned,
                paymentMethod, phoneNumber, countryCode, photoKeys, proposedTotalEur, customItems,
                gridItems, itemSize, lengthCm, widthCm, heightCm, recipientUsername, null, null);
    }

    /** Constructeur de compatibilité (sans identifiant destinataire). */
    public BidNegotiationStartRequest(BigDecimal weightKg, String description, String contentCategory,
                                      String recipientName, String recipientPhone, Boolean disclaimerSigned,
                                      String paymentMethod, String phoneNumber, String countryCode,
                                      List<String> photoKeys, BigDecimal proposedTotalEur,
                                      List<BidCustomItemRequest> customItems,
                                      List<BidGridItemRequest> gridItems, String itemSize,
                                      Integer lengthCm, Integer widthCm, Integer heightCm) {
        this(weightKg, description, contentCategory, recipientName, recipientPhone, disclaimerSigned,
                paymentMethod, phoneNumber, countryCode, photoKeys, proposedTotalEur, customItems,
                gridItems, itemSize, lengthCm, widthCm, heightCm, null);
    }

    /** Constructeur de compatibilité (sans dimensions) : la forme d'avant le bateau au m³. */
    public BidNegotiationStartRequest(BigDecimal weightKg, String description, String contentCategory,
                                      String recipientName, String recipientPhone, Boolean disclaimerSigned,
                                      String paymentMethod, String phoneNumber, String countryCode,
                                      List<String> photoKeys, BigDecimal proposedTotalEur,
                                      List<BidCustomItemRequest> customItems,
                                      List<BidGridItemRequest> gridItems, String itemSize) {
        this(weightKg, description, contentCategory, recipientName, recipientPhone, disclaimerSigned,
                paymentMethod, phoneNumber, countryCode, photoKeys, proposedTotalEur, customItems,
                gridItems, itemSize, null, null, null, null);
    }

    /** Constructeur de compatibilité (sans taille) : la forme d'avant le contrôle de taille. */
    public BidNegotiationStartRequest(BigDecimal weightKg, String description, String contentCategory,
                                      String recipientName, String recipientPhone, Boolean disclaimerSigned,
                                      String paymentMethod, String phoneNumber, String countryCode,
                                      List<String> photoKeys, BigDecimal proposedTotalEur,
                                      List<BidCustomItemRequest> customItems,
                                      List<BidGridItemRequest> gridItems) {
        this(weightKg, description, contentCategory, recipientName, recipientPhone, disclaimerSigned,
                paymentMethod, phoneNumber, countryCode, photoKeys, proposedTotalEur, customItems,
                gridItems, (String) null);
    }
}
