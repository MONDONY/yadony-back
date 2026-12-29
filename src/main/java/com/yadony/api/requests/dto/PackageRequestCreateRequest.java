package com.yadony.api.requests.dto;

import com.yadony.api.payments.cash.PaymentMethod;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

public record PackageRequestCreateRequest(
    @NotBlank @Size(max = 100) String departureCity,
    @NotBlank @Size(max = 100) String arrivalCity,
    // Facultative depuis V328 : null = « Date flexible » (toutes dates compatibles,
    // jamais urgente, expiration 60 jours après la création).
    @FutureOrPresent LocalDate desiredDate,
    // Ignorée (stockée null) sans date ; avec une date, null retombe sur 2 jours.
    @Min(0) @Max(7) Integer dateToleranceDays,
    // Maximum technique (NUMERIC(8,2), V380). Le plafond par mode (32 kg en avion et « peu importe »)
    // est appliqué au service (WeightLimits, 422 weight-too-heavy) : il dépend du mode.
    @NotNull @DecimalMin("0.5") @DecimalMax("999999.99") BigDecimal weightKg,
    // Multi-sélection jointe par virgule côté front — alignée sur BidCheckoutRequest
    // (500, cf. V171__unify_content_categories.sql pour le pourquoi).
    @NotBlank @Size(max = 500) String contentCategory,
    @Size(max = 500) String description,
    // Budget TOTAL (gross) obligatoire ; converti en net au service.
    // Garde-fou large seulement : le plafond réel dépend de la devise de la demande
    // (560 € mis à l'échelle par CurrencyBounds.maxPackageBudget, appliqué au service).
    // Une annotation ne peut pas connaître la devise ; un plafond de 560 ici valait
    // 0,85 € en franc CFA et rejetait toute demande XOF avant même le service.
    @DecimalMin("0.0") @DecimalMax("1000000.0") BigDecimal totalBudgetEur,
    @Size(max = 500) String photoUrl,
    @Size(max = 100) String pickupNeighborhood,
    @Size(max = 100) String deliveryNeighborhood,
    boolean negotiable,
    @NotEmpty Set<PaymentMethod> acceptedPaymentMethods,
    // Clés S3 des photos colis (max 4) — sous package_requests/{senderId}/. Remplace photoUrl.
    @Size(max = 4) List<String> photoKeys,
    // null/false → publication directe (comportement historique) ; true → brouillon.
    // Nullable et non primitif pour que l'absence du champ reste distincte de false.
    Boolean saveAsDraft,
    // Code promo brut (nullable), saisi à la publication — validation paresseuse
    // au paiement réel, même contrat que BidRequest.promoCode.
    @Size(max = 50) String promoCode,
    // Devise choisie pour cette demande (ex "USD"). Optionnel : absent ou vide, le
    // service retombe sur ActiveCurrencyResolver.resolve(senderId) (portefeuille,
    // sinon pays). Validée contre SupportedCurrency dans PackageRequestService,
    // jamais ici (422 currency-unsupported, pas une 400 Bean Validation).
    String currency,
    // Mode de transport voulu. Absent/null : PLANE (anciennes apps, qui ne l'envoient pas) ;
    // « ANY » : peu importe (stocké null en base) ; sinon l'un des modes, soumis aux
    // interrupteurs route/bateau dans PackageRequestService. Valeur inconnue : 422 validation.
    @Pattern(regexp = "ANY|PLANE|CAR|TRAIN|BUS|BOAT|OTHER") String transportMode,
    // Taille du colis (S, M, L, XL), facultative, jamais exigée. Chaîne et non enum : une valeur
    // inconnue donne un 422 avec « violations », pas une erreur de désérialisation.
    // Création : absente = pas de taille. Modification : ABSENTE (null) = taille conservée (ancienne
    // app) ; « NONE » = effacer la taille. Gardée en voiture, bus et « peu importe » ; toute autre
    // demande (avion, bateau, train, autre, mode absent) ramène la taille à null (ParcelFitRules).
    @Pattern(regexp = "NONE|S|M|L|XL", message = "{validation.request.item-size.pattern}") String itemSize,
    // Dimensions du colis en cm (bateau, lot 3) : obligatoires en bateau, facultatives en « peu importe »
    // mais toutes trois ou aucune (PackageRequestService, 422 boat-dimensions-required /
    // dimensions-incomplete). Le volume en m³ n'est JAMAIS lu du client : il se calcule côté serveur.
    // Modification : absentes = dimensions conservées (ancienne app) ; ignorées hors bateau et « peu importe ».
    @Min(1) @Max(400) Integer lengthCm,
    @Min(1) @Max(400) Integer widthCm,
    @Min(1) @Max(400) Integer heightCm,
    // Valeur estimée du colis ; facultative (ancienne app : absente = acceptée, et conservée en modification).
    // Au-delà de 500 € (équivalent euros), une demande publiée exige customsRiskAcknowledged (CustomsValuePolicy) ;
    // un brouillon l'enregistre sans signature, exigée à sa publication. Deux décimales au plus : la colonne
    // NUMERIC(14,2) arrondirait 500,004 à 500,00 après un verdict « au-dessus de 500 € ».
    // Ces trois champs, puis les deux pays, doivent rester en DERNIER.
    @DecimalMin(value = "0.01", message = "{validation.amount.min-cent}") @DecimalMax("100000000")
    @Digits(integer = 12, fraction = 2) BigDecimal parcelValue,
    // Devise de parcelValue ; absente = devise de la demande. Validée au service contre SupportedCurrency
    // (422 currency-unsupported), comme currency.
    String parcelValueCurrency,
    // Case « risque de saisie douanière » cochée ; sans effet à 500 € et moins.
    Boolean customsRiskAcknowledged,
    // Pays ISO-2 des villes, tels que choisis dans la liste. Facultatifs (ancienne app, ville remplie sans
    // passer par la liste) ; une valeur inexploitable est ignorée. Modification : absent = conservé tant que
    // la ville ne change pas.
    String departureCountryCode,
    String arrivalCountryCode
) {
    /** Constructeur de compatibilité (sans pays) — l'ancienne forme canonique. */
    public PackageRequestCreateRequest(
            String departureCity, String arrivalCity, LocalDate desiredDate, Integer dateToleranceDays,
            BigDecimal weightKg, String contentCategory, String description, BigDecimal totalBudgetEur,
            String photoUrl, String pickupNeighborhood, String deliveryNeighborhood, boolean negotiable,
            Set<PaymentMethod> acceptedPaymentMethods, List<String> photoKeys, Boolean saveAsDraft,
            String promoCode, String currency, String transportMode, String itemSize,
            Integer lengthCm, Integer widthCm, Integer heightCm,
            BigDecimal parcelValue, String parcelValueCurrency, Boolean customsRiskAcknowledged) {
        this(departureCity, arrivalCity, desiredDate, dateToleranceDays, weightKg, contentCategory,
            description, totalBudgetEur, photoUrl, pickupNeighborhood, deliveryNeighborhood, negotiable,
            acceptedPaymentMethods, photoKeys, saveAsDraft, promoCode, currency, transportMode, itemSize,
            lengthCm, widthCm, heightCm, parcelValue, parcelValueCurrency, customsRiskAcknowledged, null, null);
    }

    /**
     * Constructeur de compatibilité (sans valeur du colis) — l'ancienne forme canonique : valeur, devise et
     * signature absentes (null), comme chez une ancienne application.
     */
    public PackageRequestCreateRequest(
            String departureCity, String arrivalCity, LocalDate desiredDate, Integer dateToleranceDays,
            BigDecimal weightKg, String contentCategory, String description, BigDecimal totalBudgetEur,
            String photoUrl, String pickupNeighborhood, String deliveryNeighborhood, boolean negotiable,
            Set<PaymentMethod> acceptedPaymentMethods, List<String> photoKeys, Boolean saveAsDraft,
            String promoCode, String currency, String transportMode, String itemSize,
            Integer lengthCm, Integer widthCm, Integer heightCm) {
        this(departureCity, arrivalCity, desiredDate, dateToleranceDays, weightKg, contentCategory,
            description, totalBudgetEur, photoUrl, pickupNeighborhood, deliveryNeighborhood, negotiable,
            acceptedPaymentMethods, photoKeys, saveAsDraft, promoCode, currency, transportMode, itemSize,
            lengthCm, widthCm, heightCm, null, null, null);
    }

    /**
     * Constructeur de compatibilité (sans dimensions) — l'ancienne forme canonique : les dimensions y sont
     * absentes (null), comme chez une ancienne application.
     */
    public PackageRequestCreateRequest(
            String departureCity, String arrivalCity, LocalDate desiredDate, Integer dateToleranceDays,
            BigDecimal weightKg, String contentCategory, String description, BigDecimal totalBudgetEur,
            String photoUrl, String pickupNeighborhood, String deliveryNeighborhood, boolean negotiable,
            Set<PaymentMethod> acceptedPaymentMethods, List<String> photoKeys, Boolean saveAsDraft,
            String promoCode, String currency, String transportMode, String itemSize) {
        this(departureCity, arrivalCity, desiredDate, dateToleranceDays, weightKg, contentCategory,
            description, totalBudgetEur, photoUrl, pickupNeighborhood, deliveryNeighborhood, negotiable,
            acceptedPaymentMethods, photoKeys, saveAsDraft, promoCode, currency, transportMode, itemSize,
            null, null, null);
    }

    /**
     * Constructeur de compatibilité (sans promoCode ni currency) — évite de
     * retoucher tous les sites d'appel de test existants pour l'ajout de ces
     * champs optionnels.
     */
    public PackageRequestCreateRequest(
            String departureCity, String arrivalCity, LocalDate desiredDate, int dateToleranceDays,
            BigDecimal weightKg, String contentCategory, String description, BigDecimal totalBudgetEur,
            String photoUrl, String pickupNeighborhood, String deliveryNeighborhood, boolean negotiable,
            Set<PaymentMethod> acceptedPaymentMethods, List<String> photoKeys, Boolean saveAsDraft) {
        this(departureCity, arrivalCity, desiredDate, dateToleranceDays, weightKg, contentCategory,
            description, totalBudgetEur, photoUrl, pickupNeighborhood, deliveryNeighborhood, negotiable,
            acceptedPaymentMethods, photoKeys, saveAsDraft, null, null, null);
    }

    /**
     * Constructeur de compatibilité (sans currency) — évite de retoucher tous
     * les sites d'appel de test existants pour l'ajout de ce champ optionnel.
     */
    public PackageRequestCreateRequest(
            String departureCity, String arrivalCity, LocalDate desiredDate, int dateToleranceDays,
            BigDecimal weightKg, String contentCategory, String description, BigDecimal totalBudgetEur,
            String photoUrl, String pickupNeighborhood, String deliveryNeighborhood, boolean negotiable,
            Set<PaymentMethod> acceptedPaymentMethods, List<String> photoKeys, Boolean saveAsDraft,
            String promoCode) {
        this(departureCity, arrivalCity, desiredDate, dateToleranceDays, weightKg, contentCategory,
            description, totalBudgetEur, photoUrl, pickupNeighborhood, deliveryNeighborhood, negotiable,
            acceptedPaymentMethods, photoKeys, saveAsDraft, promoCode, null, null);
    }

    /**
     * Constructeur de compatibilité (sans transportMode) — l'ancienne forme canonique,
     * pour ne pas retoucher tous les sites d'appel existants.
     */
    public PackageRequestCreateRequest(
            String departureCity, String arrivalCity, LocalDate desiredDate, Integer dateToleranceDays,
            BigDecimal weightKg, String contentCategory, String description, BigDecimal totalBudgetEur,
            String photoUrl, String pickupNeighborhood, String deliveryNeighborhood, boolean negotiable,
            Set<PaymentMethod> acceptedPaymentMethods, List<String> photoKeys, Boolean saveAsDraft,
            String promoCode, String currency) {
        this(departureCity, arrivalCity, desiredDate, dateToleranceDays, weightKg, contentCategory,
            description, totalBudgetEur, photoUrl, pickupNeighborhood, deliveryNeighborhood, negotiable,
            acceptedPaymentMethods, photoKeys, saveAsDraft, promoCode, currency, null);
    }

    /**
     * Constructeur de compatibilité (sans itemSize) — l'ancienne forme canonique : la taille y est
     * absente (null), comme chez une ancienne application.
     */
    public PackageRequestCreateRequest(
            String departureCity, String arrivalCity, LocalDate desiredDate, Integer dateToleranceDays,
            BigDecimal weightKg, String contentCategory, String description, BigDecimal totalBudgetEur,
            String photoUrl, String pickupNeighborhood, String deliveryNeighborhood, boolean negotiable,
            Set<PaymentMethod> acceptedPaymentMethods, List<String> photoKeys, Boolean saveAsDraft,
            String promoCode, String currency, String transportMode) {
        this(departureCity, arrivalCity, desiredDate, dateToleranceDays, weightKg, contentCategory,
            description, totalBudgetEur, photoUrl, pickupNeighborhood, deliveryNeighborhood, negotiable,
            acceptedPaymentMethods, photoKeys, saveAsDraft, promoCode, currency, transportMode, null);
    }
}
