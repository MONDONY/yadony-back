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

public record BidRequest(
        @DecimalMin(value = "0.1", message = "{validation.bid.weight.min}")
        // Maximum technique (NUMERIC(8,2), V380) : en kilo libre rien d'autre ne borne le poids.
        @DecimalMax(value = "999999.99", message = "{validation.bid.weight.max}")
        BigDecimal weightKg,  // nullable désormais (GRID mode = pas de poids)

        @NotBlank(message = "{validation.bid.description.required}")
        String description,

        @NotBlank(message = "{validation.bid.category.required}")
        // Multi-sélection jointe par virgule côté front — alignée sur BidCheckoutRequest
        // (500, cf. V171__unify_content_categories.sql pour le pourquoi).
        @Size(max = 500, message = "{validation.bid.category.max}")
        String contentCategory,

        // Nom + numéro, OU recipientUsername (exclusifs) : la présence est contrôlée par le service
        // (BidRecipientDesignation.requireRecipient), pas par la validation du corps. Longueurs des colonnes
        // bids.recipient_name / recipient_phone (V10) : au-delà, 422 et jamais un 500 de la base.
        @Size(max = 200, message = "{validation.bid.recipient-name.max}")
        String recipientName,

        // Chiffres, espaces et + . - ( ) : même règle que la proposition négociée et le paiement par carte.
        @Size(max = 30, message = "{validation.bid.recipient-phone.max}")
        @Pattern(regexp = "[0-9+ .()-]*", message = "{validation.bid.recipient-phone.format}")
        String recipientPhone,

        @NotNull(message = "{validation.bid.disclaimer.accepted}")
        Boolean disclaimerSigned,

        String paymentMethod,

        // Mobile Money fields — nullable; required only when paymentMethod is WAVE or ORANGE_MONEY
        @Pattern(regexp = "^\\+?[1-9]\\d{6,19}$", message = "{validation.phone.e164-expected}")
        String phoneNumber,

        @Size(max = 5, message = "{validation.bid.country-code.invalid}")
        String countryCode,

        /** Code promo optionnel (insensible à la casse) — validé et racheté au paiement. */
        String promoCode,

        @Size(max = 4, message = "{validation.bid.photos.max}") List<String> photoKeys,

        @Valid List<BidGridItemRequest> gridItems,  // peut être null ou vide

        /**
         * Taille du colis (S, M, L, XL), facultative : une ancienne app n'en envoie pas, la réservation
         * est alors acceptée comme avant. Contrôlée contre la taille maximale du trajet
         * ({@code ParcelFitRules.assertFits}).
         */
        @Pattern(regexp = "S|M|L|XL", message = "{validation.request.item-size.pattern}")
        String itemSize,

        /**
         * Dimensions du colis (cm, 1 à 400), obligatoires sur un trajet bateau vendu au m³ : le volume est
         * calculé par le serveur ({@code ParcelFitRules.resolveBidVolume}), jamais envoyé. Ignorées ailleurs.
         */
        @Min(1) @Max(400) Integer lengthCm,
        @Min(1) @Max(400) Integer widthCm,
        @Min(1) @Max(400) Integer heightCm,

        /** Identifiant d'un compte Yadony destinataire : exclusif avec nom et numéro. */
        @Size(max = 64) String recipientUsername,

        /**
         * Bloc facultatif : sa présence fait de ce colis un colis achat en ligne (shopping), contrôlé par
         * {@code ShoppingGate#validateCreation} derrière le drapeau {@code yadony.shopping.enabled}. Placé AVANT la
         * valeur du colis et la case douane, qui doivent rester en DERNIER.
         */
        @Valid ShoppingDetailsRequest shopping,

        /**
         * Valeur estimée du colis, dans la devise du trajet ; facultative (une ancienne app n'en envoie pas, la
         * réservation est acceptée comme avant). Au-delà de 500 € (équivalent euros), la case
         * {@code customsRiskAcknowledged} est exigée ({@code CustomsValuePolicy}). Deux décimales au plus : la
         * colonne NUMERIC(14,2) arrondirait 500,004 à 500,00 après un verdict « au-dessus de 500 € ». Ces deux
         * champs doivent rester en DERNIER.
         */
        @DecimalMin(value = "0.01", message = "{validation.amount.min-cent}") @DecimalMax("100000000")
        @Digits(integer = 12, fraction = 2)
        BigDecimal parcelValue,

        /** Case « risque de saisie douanière » cochée ; sans effet à 500 € et moins. */
        Boolean customsRiskAcknowledged
) {
    /** Constructeur de compatibilité (sans bloc achat en ligne) : la forme d'avant le shopping. */
    public BidRequest(BigDecimal weightKg, String description, String contentCategory,
                      String recipientName, String recipientPhone, Boolean disclaimerSigned,
                      String paymentMethod, String phoneNumber, String countryCode, String promoCode,
                      List<String> photoKeys, List<BidGridItemRequest> gridItems, String itemSize,
                      Integer lengthCm, Integer widthCm, Integer heightCm, String recipientUsername,
                      BigDecimal parcelValue, Boolean customsRiskAcknowledged) {
        this(weightKg, description, contentCategory, recipientName, recipientPhone, disclaimerSigned,
                paymentMethod, phoneNumber, countryCode, promoCode, photoKeys, gridItems, itemSize,
                lengthCm, widthCm, heightCm, recipientUsername, null, parcelValue, customsRiskAcknowledged);
    }

    /** Constructeur de compatibilité (sans valeur du colis) : la forme d'avant la signature douane. */
    public BidRequest(BigDecimal weightKg, String description, String contentCategory,
                      String recipientName, String recipientPhone, Boolean disclaimerSigned,
                      String paymentMethod, String phoneNumber, String countryCode, String promoCode,
                      List<String> photoKeys, List<BidGridItemRequest> gridItems, String itemSize,
                      Integer lengthCm, Integer widthCm, Integer heightCm, String recipientUsername) {
        this(weightKg, description, contentCategory, recipientName, recipientPhone, disclaimerSigned,
                paymentMethod, phoneNumber, countryCode, promoCode, photoKeys, gridItems, itemSize,
                lengthCm, widthCm, heightCm, recipientUsername, null, null);
    }

    /** Constructeur de compatibilité (sans identifiant destinataire). */
    public BidRequest(BigDecimal weightKg, String description, String contentCategory,
                      String recipientName, String recipientPhone, Boolean disclaimerSigned,
                      String paymentMethod, String phoneNumber, String countryCode, String promoCode,
                      List<String> photoKeys, List<BidGridItemRequest> gridItems, String itemSize,
                      Integer lengthCm, Integer widthCm, Integer heightCm) {
        this(weightKg, description, contentCategory, recipientName, recipientPhone, disclaimerSigned,
                paymentMethod, phoneNumber, countryCode, promoCode, photoKeys, gridItems, itemSize,
                lengthCm, widthCm, heightCm, null);
    }

    /** Constructeur de compatibilité (sans dimensions) : la forme d'avant le bateau au m³. */
    public BidRequest(BigDecimal weightKg, String description, String contentCategory,
                      String recipientName, String recipientPhone, Boolean disclaimerSigned,
                      String paymentMethod, String phoneNumber, String countryCode, String promoCode,
                      List<String> photoKeys, List<BidGridItemRequest> gridItems, String itemSize) {
        this(weightKg, description, contentCategory, recipientName, recipientPhone, disclaimerSigned,
                paymentMethod, phoneNumber, countryCode, promoCode, photoKeys, gridItems, itemSize,
                null, null, null, null);
    }

    /** Constructeur de compatibilité (sans taille) : la forme d'avant le contrôle de taille. */
    public BidRequest(BigDecimal weightKg, String description, String contentCategory,
                      String recipientName, String recipientPhone, Boolean disclaimerSigned,
                      String paymentMethod, String phoneNumber, String countryCode, String promoCode,
                      List<String> photoKeys, List<BidGridItemRequest> gridItems) {
        this(weightKg, description, contentCategory, recipientName, recipientPhone, disclaimerSigned,
                paymentMethod, phoneNumber, countryCode, promoCode, photoKeys, gridItems, (String) null);
    }
}
