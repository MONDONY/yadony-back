package com.yadony.api.shopping;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.ParcelKind;
import com.yadony.api.matching.ShoppingGate;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.matching.dto.ShoppingDeliveryWindow;
import com.yadony.api.matching.dto.ShoppingDetailsRequest;
import com.yadony.api.matching.dto.ShoppingItemRequest;
import com.yadony.api.matching.dto.ShoppingShopDelay;
import com.yadony.api.matching.dto.ShoppingView;
import com.yadony.api.payments.cash.PaymentMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Currency;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Règles de création d'un colis achat en ligne ({@link ShoppingGate}) et écriture de sa fiche et des articles de sa
 * sélection. Appelé dans la transaction de la création du colis : un refus annule tout, la fiche naît avec l'offre ou
 * pas du tout.
 */
@Component
public class ShoppingGateAdapter implements ShoppingGate {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ShoppingGateAdapter.class);

    /** Longueurs des colonnes {@code shopping_parcels.cart_url} et {@code cart_capture_key} (V433). */
    static final int CART_URL_MAX = 500;
    static final int CART_CAPTURE_KEY_MAX = 300;

    /** Articles de la sélection par demande, et longueurs des colonnes de {@code shopping_parcel_items} (V435). */
    static final int MAX_ITEMS = 20;
    static final int ITEM_NAME_MAX = 200;
    static final int ITEM_URL_MAX = 500;
    static final int ITEM_IMAGE_KEY_MAX = 300;
    /** Quantité d'un article (absente = 1) et longueur de ses précisions, colonnes de V436 (lot 2c). */
    static final int ITEM_QUANTITY_MAX = 99;
    static final int ITEM_OPTIONS_MAX = 120;

    /** Prix d'un article : dans ]0 ; 100 000], deux décimales au plus (colonne NUMERIC(12, 2)). */
    private static final BigDecimal ITEM_PRICE_MAX = new BigDecimal("100000");
    /**
     * Échelle (exposant décimal) admise pour un prix reçu, contrôlée avant tout calcul : un {@code BigDecimal} du client
     * comme {@code 1E-300000000} ferait calculer 10^300000000 à {@code setScale} ou {@code stripTrailingZeros}.
     */
    private static final int ITEM_PRICE_SCALE_LIMIT = 10;
    private static final Pattern CURRENCY_CODE = Pattern.compile("[A-Z]{3}");
    /** Codes ISO 4217 connus du JDK : toutes les devises qu'un marchand peut afficher, celles du produit comprises. */
    private static final Set<String> ISO_CURRENCIES = Currency.getAvailableCurrencies().stream()
            .map(Currency::getCurrencyCode).collect(Collectors.toUnmodifiableSet());

    private final ShoppingProperties properties;
    private final ShoppingParcelRepository parcels;
    private final ShoppingParcelItemRepository items;
    private final ShoppingViewService viewService;
    private final ShoppingMerchantCatalog merchantCatalog;
    private final ShoppingAccountGate accountGate;

    ShoppingGateAdapter(ShoppingProperties properties, ShoppingParcelRepository parcels,
                        ShoppingParcelItemRepository items, ShoppingViewService viewService,
                        ShoppingMerchantCatalog merchantCatalog, ShoppingAccountGate accountGate) {
        this.properties = properties;
        this.parcels = parcels;
        this.items = items;
        this.viewService = viewService;
        this.merchantCatalog = merchantCatalog;
        this.accountGate = accountGate;
    }

    @Override
    public ShoppingDeliveryWindow deliveryWindow(Collection<String> merchantCodes, LocalDate today) {
        return ShoppingDeliveryWindows.window(merchantCodes, merchantCatalog::byCode,
                properties.unknownMerchantDaysMin(), properties.unknownMerchantDaysMax(), today);
    }

    @Override
    public List<ShoppingShopDelay> shopDelays() {
        return ShoppingDeliveryWindows.shopDelays(merchantCatalog.active(), properties.unknownMerchantDaysMax());
    }

    @Override
    public LocalDate checkDeliveryDate(ShoppingDeliveryWindow window, LocalDate requested) {
        return ShoppingDeliveryWindows.check(window, requested);
    }

    @Override
    public void requireEnabled() {
        properties.requireEnabled();
    }

    @Override
    public void requireEnabledFor(String firebaseUid) {
        // Interrupteur d'abord : éteint, PostHog n'est jamais appelé.
        properties.requireEnabled();
        if (!accountGate.allows(firebaseUid)) {
            log.debug("Shopping refusé : compte hors du drapeau PostHog");
            throw ShoppingProperties.featureDisabled();
        }
    }

    @Override
    public int minDaysBeforeDeparture() {
        return properties.minDaysBeforeDeparture();
    }

    @Override
    public void requireWeightAccepted(AnnouncementEntity announcement, BigDecimal weightKg) {
        BigDecimal max = announcement.isShoppingEnabled() ? announcement.getShoppingMaxKg() : null;
        if (max != null && weightKg != null && weightKg.compareTo(max) > 0) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "shopping-too-heavy",
                    "problem.shopping-too-heavy", max.stripTrailingZeros());
        }
    }

    @Override
    public boolean tripOptionRequired() {
        return properties.tripOptionRequired();
    }

    @Override
    public boolean classicPathEnabled() {
        return properties.classicPathEnabled();
    }

    @Override
    public boolean cashAllowed() {
        return properties.cashAllowed();
    }

    @Override
    public void validateCreation(AnnouncementEntity announcement, ShoppingDetailsRequest details,
                                 BigDecimal parcelValue, UUID senderId, PaymentMethod paymentMethod) {
        properties.requireEnabled();
        if (announcement.getTransportMode() != TransportMode.PLANE) {
            throw unprocessable("shopping-air-only");
        }
        // Lot 3 : l'expéditeur commande et fait livrer chez le voyageur ; « le voyageur achète » n'est pas construit
        // (contrat ouvert, refusé ici).
        // Vide = absent ; casse indifférente (« sender » vaut SENDER).
        String purchaser = blankToNull(details.purchaser());
        if (purchaser != null && !ShoppingParcelEntity.PURCHASER_SENDER.equalsIgnoreCase(purchaser.strip())) {
            throw unprocessable("shopping-purchaser-not-supported");
        }
        // Lot 4 : espèces à la livraison (le destinataire paie le voyageur, qui garde le colis tant qu'il n'est pas payé).
        // L'expéditeur ne commande rien avant ACCEPTED, donc avant que le voyageur ait réglé la commission. Refusées
        // interrupteur éteint, ou vers un magasin d'arrivée : c'est un magasinier qui remettrait le colis, et rien ne dit
        // qu'il encaisse. cashAllowed() et non properties : le port reste la seule source (bouchonnable en test).
        if (paymentMethod == PaymentMethod.CASH && (!cashAllowed() || announcement.getArrivalStoreId() != null)) {
            throw unprocessable("shopping-cash-not-allowed");
        }
        // Trajet de société avec un magasin de départ : la remise y est prévue au magasin, et la réception d'un achat en
        // magasin n'existe pas encore (conception, non-objectifs). L'achat serait livré chez le voyageur à tort.
        if (announcement.getDepartureStoreId() != null) {
            throw unprocessable("shopping-store-trip-not-supported");
        }
        if (parcelValue == null) {
            throw unprocessable("shopping-value-required");
        }
        LocalDate expected = details.expectedDeliveryDate();
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        if (expected.isBefore(today)) {
            throw unprocessable("shopping-delivery-in-past");
        }
        // Fin du délai des boutiques de la commande (lot 4 : jamais avant, quelle que soit la boutique), sur tous les
        // chemins de création : le back recalcule toujours, ni la date de l'app ni la boutique déclarée ne sont crues
        // sur parole (boutique déduite du lien de chaque article, la plus lente l'emporte).
        checkDeliveryDate(deliveryWindow(merchantCodes(details), today), expected);
        LocalDate departure = announcement.getDepartureDate();
        if (departure != null && expected.isAfter(departure.minusDays(properties.minDaysBeforeDeparture()))) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "shopping-delivery-too-late",
                    "problem.shopping-delivery-too-late", properties.minDaysBeforeDeparture());
        }
        // Ce que l'expéditeur achètera part avec la demande : le voyageur le voit avant d'accepter, et l'expéditeur
        // n'achète rien avant cette acceptation. Preuve : au moins un article de la sélection, ou une capture du panier.
        // Le lien du panier mène le plus souvent à l'accueil du marchand : contrôlé s'il est fourni, plus suffisant
        // seul (lot 2b). Chaque saisie donnée est contrôlée, même si une autre suffirait.
        merchantName(details);
        List<Item> selection = items(details, senderId);
        cartUrl(details);
        String cartCaptureKey = cartCaptureKey(details, senderId);
        if (selection.isEmpty() && cartCaptureKey == null) {
            throw unprocessable("shopping-cart-proof-required");
        }
    }

    @Override
    public void recordCreation(BidEntity savedBid, ShoppingDetailsRequest details) {
        UUID bidId = savedBid.getId();
        var existing = parcels.findByBidId(bidId);
        if (details == null) {
            // Reprise d'un paiement en attente par une demande ordinaire : la fiche de l'ancienne demande tombe, ses
            // articles aussi. Capture du panier et images en sont détachées : plus revendiquées, le rapprochement R2
            // supprime les orphelines.
            existing.ifPresent(parcel -> {
                parcel.setCartCaptureKey(null);
                parcel.softDelete();
                parcels.save(parcel);
            });
            retireItems(bidId);
            return;
        }
        // Une image (capture du panier ou photo d'un article) sert une seule demande vivante. Refus avant toute
        // écriture ; la transaction de la création annule le reste.
        String cartCaptureKey = blankToNull(details.cartCaptureKey());
        List<Item> selection = items(details, savedBid.getSenderId());
        if (cartCaptureKey != null && usedByAnotherLiveRequest(cartCaptureKey, bidId)) {
            throw invalidPhotoKey();
        }
        for (Item item : selection) {
            if (item.imageKey() != null && usedByAnotherLiveRequest(item.imageKey(), bidId)) {
                throw invalidPhotoKey();
            }
        }
        String merchantName = merchantName(details);
        ShoppingParcelEntity parcel = existing.orElseGet(() ->
                new ShoppingParcelEntity(bidId, merchantName, details.expectedDeliveryDate()));
        parcel.setMerchantCode(blankToNull(details.merchantCode()));
        // Contrôlé par validateCreation (SENDER ou absent) : seul mode construit.
        parcel.setPurchaser(ShoppingParcelEntity.PURCHASER_SENDER);
        parcel.setMerchantName(merchantName);
        parcel.setExpectedDeliveryDate(details.expectedDeliveryDate());
        // Clés déjà contrôlées par validateCreation, dans la même transaction : seulement nettoyées ici.
        parcel.setCartUrl(blankToNull(details.cartUrl()));
        if (!java.util.Objects.equals(parcel.getCartCaptureKey(), cartCaptureKey)) {
            // Nouvelle capture à la reprise : le marqueur de purge de l'ancienne ne la couvre pas.
            parcel.setCartCaptureKey(cartCaptureKey);
            parcel.setCartCapturePurgedAt(null);
        }
        parcels.save(parcel);

        // Reprise : la sélection envoyée remplace l'ancienne (aucune ligne à une demande neuve).
        retireItems(bidId);
        for (int position = 0; position < selection.size(); position++) {
            Item item = selection.get(position);
            ShoppingParcelItemEntity row = new ShoppingParcelItemEntity(bidId, position, item.name(),
                    item.productUrl());
            row.setPriceAmount(item.priceAmount());
            row.setPriceCurrency(item.priceCurrency());
            row.setImageKey(item.imageKey());
            row.setQuantity(item.quantity());
            row.setOptions(item.options());
            // Code hors vitrine (« Autre site ») : accepté, enregistré nul.
            row.setMerchantCode(item.merchantCode() == null ? null
                    : merchantCatalog.byCode(item.merchantCode()).map(m -> m.code()).orElse(null));
            items.save(row);
        }
    }

    @Override
    public void requireReceptionConsent(BidEntity bid) {
        if (bid.getParcelKind() != ParcelKind.SHOPPING) {
            return;
        }
        boolean consented = parcels.findByBidId(bid.getId())
                .map(parcel -> parcel.getConsentAt() != null)
                .orElse(false);
        if (!consented) {
            throw unprocessable("shopping-reception-consent-required");
        }
    }

    @Override
    public Optional<ShoppingView> viewFor(BidEntity bid, boolean callerIsSender, boolean callerIsTraveler,
                                          boolean singleBid) {
        if (bid.getParcelKind() != ParcelKind.SHOPPING) {
            return Optional.empty();
        }
        return viewService.viewFor(bid, callerIsSender, callerIsTraveler, singleBid);
    }

    @Override
    public LocalDate orderBefore(ShoppingView view, LocalDate departureDate) {
        if (view == null || departureDate == null) {
            return null;
        }
        // Mêmes boutiques qu'à la création (merchantCodes) : celle de la demande et celle de chaque article. Un article
        // sans boutique compte comme « Autre site », sauf si aucun article n'en porte (ancien build).
        List<ShoppingView.ItemView> selection = view.items() == null ? List.of() : view.items();
        boolean itemsNameTheirShop = selection.stream().anyMatch(item -> blankToNull(item.merchantCode()) != null);
        List<String> codes = new ArrayList<>();
        codes.add(blankToNull(view.merchantCode()));
        for (ShoppingView.ItemView item : selection) {
            String code = blankToNull(item.merchantCode());
            if (code != null || itemsNameTheirShop) {
                codes.add(code);
            }
        }
        LocalDate latestDelivery = departureDate.minusDays(properties.minDaysBeforeDeparture());
        long maxDays = java.time.temporal.ChronoUnit.DAYS.between(latestDelivery,
                deliveryWindow(codes, latestDelivery).max());
        return latestDelivery.minusDays(maxDays);
    }

    @Override
    public boolean isDeferred(UUID bidId) {
        return bidId != null && parcels.findByBidId(bidId).map(parcel -> parcel.getDeferredAt() != null).orElse(false);
    }

    @Override
    public boolean isReceivedConform(UUID bidId) {
        return bidId != null && parcels.findByBidId(bidId).map(ShoppingParcelEntity::isReceivedConform).orElse(false);
    }

    @Override
    public boolean hasProblemReported(UUID bidId) {
        return bidId != null && parcels.findByBidId(bidId).map(ShoppingParcelEntity::isProblemReported).orElse(false);
    }

    // ── Articles de la sélection ─────────────────────────────────────────────

    /** Article contrôlé et nettoyé, prêt à écrire. Jamais journalisé (nom, lien et précisions). */
    private record Item(String name, BigDecimal priceAmount, String priceCurrency, String productUrl,
                        String imageKey, int quantity, String options, String merchantCode) {
    }

    /**
     * Codes de boutique de la commande, pour la fenêtre de livraison : ceux déclarés (bloc et articles), puis ceux
     * déduits du lien de chaque article ; une entrée nulle compte comme « Autre site » (fourchette prudente, date figée
     * si lente). La boutique la plus lente fixe la fenêtre.
     *
     * <p>Codes déclarés. Requête d'un build du lot 3 (marqueur : champ {@code purchaser} présent, ou au moins un
     * article avec son {@code merchantCode} ; un ancien build n'envoie ni l'un ni l'autre) : un bloc sans code et
     * chaque article sans code comptent comme « Autre site », la saisie libre reste toujours prudente. Ancien build
     * (jusqu'au 1188) : seuls les codes renseignés comptent (ses articles n'ont jamais de code) ; aucun code du tout =
     * « Autre site ».
     *
     * <p>Codes déduits : la boutique de la vitrine dont le site porte le lien de l'article
     * ({@link ShoppingMerchantCatalog#codesForHost}). Le code déclaré n'est jamais cru sur parole : « Amazon » avec des
     * articles AliExpress prend la fenêtre d'AliExpress. La déduction ne fait qu'ajouter : la fenêtre n'est jamais plus
     * courte que celle des seuls codes déclarés (aucun code déclaré : « Autre site » reste compté). Un article d'un
     * site hors vitrine n'ajoute rien, comme avant.
     */
    private List<String> merchantCodes(ShoppingDetailsRequest details) {
        List<ShoppingItemRequest> selection = details.items() == null ? List.of() : details.items();
        boolean lot3Build = blankToNull(details.purchaser()) != null || selection.stream()
                .anyMatch(item -> item != null && blankToNull(item.merchantCode()) != null);
        List<String> codes = new ArrayList<>();
        String code = blankToNull(details.merchantCode());
        if (code != null || lot3Build) {
            codes.add(code);
        }
        for (ShoppingItemRequest item : selection) {
            String itemCode = item == null ? null : blankToNull(item.merchantCode());
            if (itemCode == null ? lot3Build : !codes.contains(itemCode)) {
                codes.add(itemCode);
            }
        }
        for (ShoppingItemRequest item : selection) {
            if (item == null) {
                continue;
            }
            for (String deduced : merchantCatalog.codesForHost(ShoppingInputs.httpsHost(item.productUrl()))) {
                if (codes.isEmpty()) {
                    // Aucun code déclaré : « Autre site », comme avant ; la boutique déduite s'y ajoute.
                    codes.add(null);
                }
                if (!codes.contains(deduced)) {
                    codes.add(deduced);
                }
            }
        }
        return codes;
    }

    /**
     * Articles de la demande, contrôlés dans cet ordre (422) : 20 au plus ({@code shopping-too-many-items}) ; puis pour
     * chaque article, nom, prix et devise, quantité et précisions ({@code shopping-invalid-item}), lien
     * ({@code shopping-invalid-item-url}), image ({@code invalid-photo-key}). Absents = aucun.
     */
    private static List<Item> items(ShoppingDetailsRequest details, UUID senderId) {
        List<ShoppingItemRequest> raw = details.items();
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        if (raw.size() > MAX_ITEMS) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "shopping-too-many-items",
                    "problem.shopping-too-many-items", MAX_ITEMS);
        }
        List<Item> selection = new ArrayList<>(raw.size());
        for (ShoppingItemRequest item : raw) {
            if (item == null) {
                throw unprocessable("shopping-invalid-item");
            }
            String name = itemName(item.name());
            BigDecimal price = itemPrice(item.priceAmount());
            String currency = itemCurrency(item.priceCurrency());
            if ((price == null) != (currency == null)) {
                throw unprocessable("shopping-invalid-item");
            }
            int quantity = itemQuantity(item.quantity());
            String options = itemOptions(item.options());
            String url = ShoppingInputs.publicHttpsUrl(item.productUrl(), ITEM_URL_MAX, "shopping-invalid-item-url");
            String imageKey = ShoppingInputs.ownedCaptureKeyOrNull(item.imageKey(), senderId, ITEM_IMAGE_KEY_MAX);
            selection.add(new Item(name, price, currency, url, imageKey, quantity, options,
                    blankToNull(item.merchantCode())));
        }
        return selection;
    }

    /**
     * Nom affiché au voyageur ({@link ShoppingInputs#visibleText}) : caractères de format invisibles retirés (espaces
     * de largeur nulle, marques et renversements de sens d'écriture, U+FEFF...), qui pourraient masquer ou retourner le
     * nom affiché, puis blancs regroupés en une espace et rognés ; vide, trop long ou porteur d'un caractère de
     * contrôle (refusé par la base, jamais montré) : 422 {@code shopping-invalid-item}.
     */
    private static String itemName(String raw) {
        String name = ShoppingInputs.visibleText(raw);
        if (name.isEmpty() || name.length() > ITEM_NAME_MAX || ShoppingInputs.hasControlCharacter(name)) {
            throw unprocessable("shopping-invalid-item");
        }
        return name;
    }

    /**
     * Quantité voulue : absente = 1 (corps du build #952 et avant) ; hors de [1 ; 99] : 422 {@code shopping-invalid-item}.
     */
    private static int itemQuantity(Integer raw) {
        if (raw == null) {
            return 1;
        }
        if (raw < 1 || raw > ITEM_QUANTITY_MAX) {
            throw unprocessable("shopping-invalid-item");
        }
        return raw;
    }

    /**
     * Précisions (taille, couleur, détail) montrées au voyageur : nettoyées comme le nom
     * ({@link ShoppingInputs#visibleText}) ; vides une fois nettoyées = aucune (null) ; plus de 120 caractères ou
     * porteuses d'un caractère de contrôle : 422 {@code shopping-invalid-item}. Le texte n'est jamais repris dans le
     * message d'erreur.
     */
    private static String itemOptions(String raw) {
        String options = ShoppingInputs.visibleText(raw);
        if (options.isEmpty()) {
            return null;
        }
        if (options.length() > ITEM_OPTIONS_MAX || ShoppingInputs.hasControlCharacter(options)) {
            throw unprocessable("shopping-invalid-item");
        }
        return options;
    }

    /**
     * Prix dans ]0 ; 100 000], deux décimales significatives au plus (39,95 et 39,950 acceptés, 39,955 refusé : jamais
     * arrondi en silence), mis à l'échelle des centimes (colonne NUMERIC(12, 2)) ; absent = aucun. Tout en coût borné, dans
     * cet ordre : signe et plafond ({@code compareTo} compare d'abord les exposants), échelle dans
     * [-10 ; 10] ({@code ITEM_PRICE_SCALE_LIMIT}), puis seulement la mise à l'échelle exacte.
     * Refus : 422 {@code shopping-invalid-item}.
     */
    private static BigDecimal itemPrice(BigDecimal raw) {
        if (raw == null) {
            return null;
        }
        if (raw.signum() <= 0 || raw.compareTo(ITEM_PRICE_MAX) > 0
                || raw.scale() > ITEM_PRICE_SCALE_LIMIT || raw.scale() < -ITEM_PRICE_SCALE_LIMIT) {
            throw unprocessable("shopping-invalid-item");
        }
        try {
            return raw.setScale(2, RoundingMode.UNNECESSARY);
        } catch (ArithmeticException moreThanTwoDecimals) {
            throw unprocessable("shopping-invalid-item");
        }
    }

    /**
     * Devise : code ISO 4217 à trois lettres majuscules connu (une devise en minuscules est refusée, pas devinée ;
     * {@code ZZZ} aussi) ; vide = aucune.
     */
    private static String itemCurrency(String raw) {
        if (ShoppingInputs.isBlank(raw)) {
            return null;
        }
        String code = raw.strip();
        if (!CURRENCY_CODE.matcher(code).matches() || !ISO_CURRENCIES.contains(code)) {
            throw unprocessable("shopping-invalid-item");
        }
        return code;
    }

    /** Une autre demande vivante porte-t-elle déjà cette image, comme capture du panier ou photo d'un article ? */
    private boolean usedByAnotherLiveRequest(String key, UUID bidId) {
        return parcels.existsLiveCartCaptureOnOtherBid(key, bidId) || items.existsLiveImageOnOtherBid(key, bidId);
    }

    /** Articles vivants de la demande supprimés en douceur et détachés de leur image (reprise). */
    private void retireItems(UUID bidId) {
        for (ShoppingParcelItemEntity old : items.findByBidIdOrderByPositionAsc(bidId)) {
            old.retire();
            items.save(old);
        }
    }

    /**
     * Nom de la boutique montré au voyageur, nettoyé comme le nom d'un article ({@link ShoppingInputs#visibleText}) :
     * un renversement de sens d'écriture ou un caractère invisible pourrait usurper le nom affiché. Fait seulement
     * d'invisibles, ou porteur d'un caractère de contrôle (NUL refusé par la base) : 422 {@code validation}
     * ({@code violations.merchantName}), comme la validation du corps.
     */
    private static String merchantName(ShoppingDetailsRequest details) {
        String name = ShoppingInputs.visibleText(details.merchantName());
        if (name.isEmpty() || ShoppingInputs.hasControlCharacter(name)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "validation", "problem.validation",
                    java.util.Map.of("violations", java.util.Map.of("merchantName", "invalid")));
        }
        return name;
    }

    // ── Preuve du panier ─────────────────────────────────────────────────────

    /** Lien du panier, montré au voyageur : facultatif, sans identifiant ni fragment s'il est donné. */
    private static String cartUrl(ShoppingDetailsRequest details) {
        return ShoppingInputs.publicHttpsUrlOrNull(details.cartUrl(), CART_URL_MAX, "shopping-invalid-cart-url");
    }

    private static String cartCaptureKey(ShoppingDetailsRequest details, UUID senderId) {
        return ShoppingInputs.ownedCaptureKeyOrNull(details.cartCaptureKey(), senderId, CART_CAPTURE_KEY_MAX);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static YadonyBusinessException invalidPhotoKey() {
        return YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-photo-key",
                "problem.invalid-photo-key");
    }

    private static YadonyBusinessException unprocessable(String code) {
        return YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, code, "problem." + code);
    }
}
