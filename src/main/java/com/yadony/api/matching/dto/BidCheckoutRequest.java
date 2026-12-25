package com.yadony.api.matching.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

public record BidCheckoutRequest(
        @NotNull UUID announcementId,
        // Nullable en mode MIXED (grille seule) — validé côté service
        // Maximum technique (NUMERIC(8,2), V380) : en kilo libre rien d'autre ne borne le poids.
        @DecimalMin(value = "0.0")
        @DecimalMax(value = "999999.99", message = "{validation.bid.weight.max}") BigDecimal weightKg,
        @Size(max = 1000) String description,
        // Multi-sélection jointe par virgule côté front : le catalogue canonique complet
        // joint fait 216 caractères, donc 500 laisse de la marge pour la saisie libre.
        // NE PAS redescendre sous ~220 : deux libellés canoniques joints dépassent déjà
        // 50 (l'ancienne limite) — cf. V171__unify_content_categories.sql.
        @Size(max = 500) String contentCategory,
        @Size(max = 200, message = "{validation.bid.recipient-name.max}") String recipientName,
        // Chiffres, espaces et + . - ( ) : même règle que la proposition négociée et l'offre ferme.
        @Size(max = 30, message = "{validation.bid.recipient-phone.max}")
        @Pattern(regexp = "[0-9+ .()-]*", message = "{validation.bid.recipient-phone.format}") String recipientPhone,
        @AssertTrue(message = "{validation.bid.disclaimer.signed}") Boolean disclaimerSigned,
        @Size(max = 4) List<String> photoKeys,
        @Valid List<BidGridItemRequest> gridItems,
        // null/true → carte réutilisable (setup_future_usage=off_session) ; false → non enregistrée.
        // Modifiable ensuite via PATCH /payments/intents/{id}/save-payment-method.
        Boolean savePaymentMethod,
        // Taille du colis (S, M, L, XL), facultative (ancienne app : absente = acceptée comme avant).
        @Pattern(regexp = "S|M|L|XL", message = "{validation.request.item-size.pattern}") String itemSize,
        // Dimensions du colis (cm), obligatoires sur un trajet bateau vendu au m³ (volume calculé par le
        // serveur, jamais envoyé), ignorées ailleurs. Aucun montant : le serveur recalcule le prix.
        @Min(1) @Max(400) Integer lengthCm,
        @Min(1) @Max(400) Integer widthCm,
        @Min(1) @Max(400) Integer heightCm,
        // Identifiant d'un compte Yadony destinataire : exclusif avec recipientName / recipientPhone (service).
        @Size(max = 64) String recipientUsername,
        // Code promo accepté par le devis (/bids/quote), facultatif (ancienne app : absent, prix plein). Relu
        // strictement au paiement : devenu invalide, 422 promo-* plutôt qu'un débit au prix plein. 40 = bids.promo_code.
        @Size(max = 40) String promoCode,
        // Bloc facultatif : sa présence fait de ce colis un colis achat en ligne (shopping), contrôlé par
        // ShoppingGate#validateCreation derrière le drapeau yadony.shopping.enabled (carte implicite ici). Placé AVANT
        // la valeur du colis et la case douane, qui doivent rester en DERNIER.
        @Valid ShoppingDetailsRequest shopping,
        // Valeur estimée du colis, dans la devise du trajet ; facultative (ancienne app : absente = acceptée).
        // Au-delà de 500 € (équivalent euros), customsRiskAcknowledged est exigé (CustomsValuePolicy), avant tout
        // paiement. Deux décimales au plus : la colonne NUMERIC(14,2) arrondirait 500,004 à 500,00 après un
        // verdict « au-dessus de 500 € ». Ces deux champs doivent rester en DERNIER.
        @DecimalMin(value = "0.01", message = "{validation.amount.min-cent}") @DecimalMax("100000000")
        @Digits(integer = 12, fraction = 2)
        BigDecimal parcelValue,
        // Case « risque de saisie douanière » cochée ; sans effet à 500 € et moins.
        Boolean customsRiskAcknowledged
) {
    /** Constructeur sans code promo (forme d'avant le code promo par carte). */
    public BidCheckoutRequest(UUID announcementId, BigDecimal weightKg,
                              String description, String contentCategory, String recipientName,
                              String recipientPhone, Boolean disclaimerSigned, List<String> photoKeys,
                              List<BidGridItemRequest> gridItems, Boolean savePaymentMethod, String itemSize,
                              Integer lengthCm, Integer widthCm, Integer heightCm, String recipientUsername,
                              ShoppingDetailsRequest shopping,
                              BigDecimal parcelValue, Boolean customsRiskAcknowledged) {
        this(announcementId, weightKg, description, contentCategory, recipientName, recipientPhone,
                disclaimerSigned, photoKeys, gridItems, savePaymentMethod, itemSize, lengthCm, widthCm, heightCm,
                recipientUsername, null, shopping, parcelValue, customsRiskAcknowledged);
    }

    /** Constructeur sans bloc achat en ligne (forme d'avant le shopping). */
    public BidCheckoutRequest(UUID announcementId, BigDecimal weightKg,
                              String description, String contentCategory, String recipientName,
                              String recipientPhone, Boolean disclaimerSigned, List<String> photoKeys,
                              List<BidGridItemRequest> gridItems, Boolean savePaymentMethod, String itemSize,
                              Integer lengthCm, Integer widthCm, Integer heightCm, String recipientUsername,
                              BigDecimal parcelValue, Boolean customsRiskAcknowledged) {
        this(announcementId, weightKg, description, contentCategory, recipientName, recipientPhone,
                disclaimerSigned, photoKeys, gridItems, savePaymentMethod, itemSize, lengthCm, widthCm, heightCm,
                recipientUsername, null, parcelValue, customsRiskAcknowledged);
    }

    /** Constructeur sans valeur du colis (forme d'avant la signature douane). */
    public BidCheckoutRequest(UUID announcementId, BigDecimal weightKg,
                              String description, String contentCategory, String recipientName,
                              String recipientPhone, Boolean disclaimerSigned, List<String> photoKeys,
                              List<BidGridItemRequest> gridItems, Boolean savePaymentMethod, String itemSize,
                              Integer lengthCm, Integer widthCm, Integer heightCm, String recipientUsername) {
        this(announcementId, weightKg, description, contentCategory, recipientName, recipientPhone,
                disclaimerSigned, photoKeys, gridItems, savePaymentMethod, itemSize, lengthCm, widthCm, heightCm,
                recipientUsername, null, null);
    }

    /** Constructeur sans identifiant destinataire (forme d'avant la désignation par identifiant). */
    public BidCheckoutRequest(UUID announcementId, BigDecimal weightKg,
                              String description, String contentCategory, String recipientName,
                              String recipientPhone, Boolean disclaimerSigned, List<String> photoKeys,
                              List<BidGridItemRequest> gridItems, Boolean savePaymentMethod, String itemSize,
                              Integer lengthCm, Integer widthCm, Integer heightCm) {
        this(announcementId, weightKg, description, contentCategory, recipientName, recipientPhone,
                disclaimerSigned, photoKeys, gridItems, savePaymentMethod, itemSize, lengthCm, widthCm, heightCm,
                null);
    }

    /** Constructeur sans dimensions (forme d'avant le bateau au m³). */
    public BidCheckoutRequest(UUID announcementId, BigDecimal weightKg,
                              String description, String contentCategory, String recipientName,
                              String recipientPhone, Boolean disclaimerSigned, List<String> photoKeys,
                              List<BidGridItemRequest> gridItems, Boolean savePaymentMethod, String itemSize) {
        this(announcementId, weightKg, description, contentCategory, recipientName, recipientPhone,
                disclaimerSigned, photoKeys, gridItems, savePaymentMethod, itemSize, null, null, null, null);
    }

    /** Constructeur sans taille (forme d'avant le contrôle de taille). */
    public BidCheckoutRequest(UUID announcementId, BigDecimal weightKg,
                              String description, String contentCategory, String recipientName,
                              String recipientPhone, Boolean disclaimerSigned, List<String> photoKeys,
                              List<BidGridItemRequest> gridItems, Boolean savePaymentMethod) {
        this(announcementId, weightKg, description, contentCategory,
                recipientName, recipientPhone, disclaimerSigned, photoKeys, gridItems, savePaymentMethod, (String) null);
    }

    /** Constructeur historique (sans savePaymentMethod) — équivalent au défaut null. */
    public BidCheckoutRequest(UUID announcementId, BigDecimal weightKg,
                              String description, String contentCategory, String recipientName,
                              String recipientPhone, Boolean disclaimerSigned, List<String> photoKeys,
                              List<BidGridItemRequest> gridItems) {
        this(announcementId, weightKg, description, contentCategory,
                recipientName, recipientPhone, disclaimerSigned, photoKeys, gridItems, null, (String) null);
    }
}
