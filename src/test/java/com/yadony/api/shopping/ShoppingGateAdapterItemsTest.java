package com.yadony.api.shopping;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.matching.dto.ShoppingDetailsRequest;
import com.yadony.api.matching.dto.ShoppingItemRequest;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Articles de la sélection joints à une demande d'achat en ligne (lot 2b) : au moins un article OU une capture du panier
 * suffit (D2), un lien du panier seul ne suffit plus mais reste contrôlé, le corps d'un build 1186 (capture + lien,
 * sans {@code items}) passe toujours. Chaque article est contrôlé avant toute écriture, son image ne sert qu'à une demande
 * vivante, et une reprise remplace les articles en détachant les anciennes images. Lot 2c : quantité (1 à 99, absente =
 * 1) et précisions (nettoyées comme le nom, 120 caractères au plus, vides = absentes) facultatives, le corps du build
 * #952 (sans l'une ni l'autre) passe sans erreur.
 */
@DisplayName("Articles de la sélection dans une demande d'achat en ligne : contrôles et écriture")
class ShoppingGateAdapterItemsTest {

    private static final UUID SENDER = UUID.randomUUID();
    private static final BigDecimal VALUE = new BigDecimal("40");
    private static final String CART_URL = "https://www.zara.com/fr/fr/shop/cart";
    private static final String ROBE_URL = "https://www.zara.com/fr/fr/robe-midi-p02731.html";

    private final ShoppingParcelRepository parcels = mock(ShoppingParcelRepository.class);
    private final ShoppingParcelItemRepository items = mock(ShoppingParcelItemRepository.class);
    private final ShoppingViewService viewService = mock(ShoppingViewService.class);
    private final ShoppingGateAdapter gate =
            new ShoppingGateAdapter(new ShoppingProperties(true, 2, 60, 30, 10, 25, true, true), parcels, items,
                    viewService, new ShoppingMerchantCatalog(new DefaultResourceLoader()), uid -> true);

    // ── Décor ────────────────────────────────────────────────────────────────

    private static AnnouncementEntity planeTrip() {
        AnnouncementEntity trip = new AnnouncementEntity();
        trip.setTransportMode(TransportMode.PLANE);
        trip.setDepartureDate(LocalDate.now(ZoneOffset.UTC).plusDays(10));
        return trip;
    }

    private static ShoppingItemRequest item(String name) {
        return new ShoppingItemRequest(name, new BigDecimal("39.95"), "EUR", ROBE_URL, null);
    }

    private static ShoppingItemRequest item(String name, String price, String currency, String url, String imageKey) {
        return new ShoppingItemRequest(name, price == null ? null : new BigDecimal(price), currency, url, imageKey);
    }

    private static ShoppingDetailsRequest details(String cartUrl, String cartCaptureKey,
                                                  List<ShoppingItemRequest> items) {
        return new ShoppingDetailsRequest("zara", "Zara", LocalDate.now(ZoneOffset.UTC).plusDays(7), cartUrl,
                cartCaptureKey, items);
    }

    private static ShoppingDetailsRequest withItems(ShoppingItemRequest... items) {
        return details(null, null, Arrays.asList(items));
    }

    private static void assertRefusal(ThrowingCallable call, String code) {
        assertThatThrownBy(call).as(code).isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
            assertThat(e.getErrorCode()).isEqualTo(code);
        });
    }

    private void validate(ShoppingDetailsRequest details) {
        gate.validateCreation(planeTrip(), details, VALUE, SENDER, PaymentMethod.STRIPE);
    }

    private static BidEntity savedBid() {
        BidEntity bid = new BidEntity();
        ReflectionTestUtils.setField(bid, "id", UUID.randomUUID());
        bid.setSenderId(SENDER);
        return bid;
    }

    private static ShoppingParcelItemEntity storedItem(UUID bidId, int position, String imageKey) {
        ShoppingParcelItemEntity item = new ShoppingParcelItemEntity(bidId, position, "Ancien article " + position,
                ROBE_URL);
        item.setImageKey(imageKey);
        return item;
    }

    /** Lignes neuves enregistrées par l'appel (les anciennes, supprimées en douceur, écartées). */
    private List<ShoppingParcelItemEntity> insertedItems() {
        ArgumentCaptor<ShoppingParcelItemEntity> saved = ArgumentCaptor.forClass(ShoppingParcelItemEntity.class);
        verify(items, atLeastOnce()).save(saved.capture());
        return saved.getAllValues().stream().filter(i -> i.getDeletedAt() == null).toList();
    }

    // ── Preuve : articles ou capture (D2) ────────────────────────────────────

    @Test
    @DisplayName("un article, ni capture ni lien : preuve suffisante, rien de lu ni d'écrit")
    void itemsAloneAreEnoughProof() {
        assertThatCode(() -> validate(withItems(item("Robe midi satinée")))).doesNotThrowAnyException();
        verifyNoInteractions(parcels, items, viewService);
    }

    @Test
    @DisplayName("lien du panier seul (sans article ni capture) : 422 shopping-cart-proof-required")
    void cartUrlAloneIsNoLongerEnough() {
        assertRefusal(() -> validate(details(CART_URL, null, null)), "shopping-cart-proof-required");
        assertRefusal(() -> validate(details(CART_URL, null, List.of())), "shopping-cart-proof-required");
        // Toujours contrôlé quand il est fourni, même avec une preuve valable à côté.
        assertRefusal(() -> validate(details("http://www.zara.com/cart", null, List.of(item("Robe")))),
                "shopping-invalid-cart-url");
    }

    @Test
    @DisplayName("corps d'un build 1186 (capture + lien, sans items) : accepté, lien et capture enregistrés")
    void legacyCaptureAndLinkStillAccepted() {
        String capture = "bids/" + SENDER + "/1700000000_cart.jpg";
        ShoppingDetailsRequest legacy = new ShoppingDetailsRequest("zara", "Zara",
                LocalDate.now(ZoneOffset.UTC).plusDays(7), CART_URL, capture);
        assertThat(legacy.items()).isNull();

        assertThatCode(() -> validate(legacy)).doesNotThrowAnyException();

        BidEntity bid = savedBid();
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.empty());
        gate.recordCreation(bid, legacy);

        ArgumentCaptor<ShoppingParcelEntity> saved = ArgumentCaptor.forClass(ShoppingParcelEntity.class);
        verify(parcels).save(saved.capture());
        assertThat(saved.getValue().getCartUrl()).isEqualTo(CART_URL);
        assertThat(saved.getValue().getCartCaptureKey()).isEqualTo(capture);
        verify(items, never()).save(any());
    }

    @Test
    @DisplayName("20 articles : acceptés ; 21 : 422 shopping-too-many-items")
    void rejectsTwentyOneItems() {
        List<ShoppingItemRequest> twenty = IntStream.range(0, 20).mapToObj(i -> item("Article " + i)).toList();
        assertThatCode(() -> validate(details(null, null, twenty))).doesNotThrowAnyException();

        List<ShoppingItemRequest> twentyOne = new ArrayList<>(twenty);
        twentyOne.add(item("Article 20"));
        assertRefusal(() -> validate(details(null, null, twentyOne)), "shopping-too-many-items");
        // Le compte passe avant le contenu : 21 articles dont un invalide, toujours « trop d'articles ».
        twentyOne.set(0, item(" "));
        assertRefusal(() -> validate(details(null, null, twentyOne)), "shopping-too-many-items");
    }

    @Test
    @DisplayName("lien d'article non https, avec identifiants, fragment, espace, vide ou trop long : 422 shopping-invalid-item-url")
    void rejectsBadItemUrls() {
        for (String url : new String[]{"http://zara.com/a", "https://u:p@zara.com/a", "https://zara.com/a#x",
                "javascript:alert(1)", "https:// zara.com", "https://", "", "  ", null,
                "https://zara.com/" + "a".repeat(500),
                // Contre-oblique (lu comme « / » par le navigateur) et caractères de format invisibles.
                "https://\\/www.zara.com@evil.example/", "https://\\evil.example/", "https://www.zara.com\\@evil.example/",
                "https://www.zara.com/\u202Elmth.robe", "https://www.zara\u200B.com/robe"}) {
            assertRefusal(() -> validate(withItems(item("Robe", null, null, url, null))),
                    "shopping-invalid-item-url");
        }
        // Un « @ » dans le chemin (pas dans l'autorité) et un lien en majuscules restent permis.
        for (String url : new String[]{"https://www.zara.com/@zara/robe", "HTTPS://WWW.ZARA.COM/FR/ROBE",
                "  " + ROBE_URL + "  "}) {
            assertThatCode(() -> validate(withItems(item("Robe", null, null, url, null)))).as(url)
                    .doesNotThrowAnyException();
        }
    }

    @Test
    @DisplayName("prix sans devise, devise sans prix, nul, au-delà de 100 000 ou devise mal écrite : 422 shopping-invalid-item")
    void rejectsPriceWithoutCurrencyAndZero() {
        String[][] refused = {{"39.95", null}, {null, "EUR"}, {"0", "EUR"}, {"100000.01", "EUR"}, {"9.9", "eur"},
                {"-1", "EUR"}, {"9.9", "EU"}, {"9.9", "EURO"}, {"0.001", "EUR"}};
        for (String[] price : refused) {
            assertRefusal(() -> validate(withItems(item("Robe", price[0], price[1], ROBE_URL, null))),
                    "shopping-invalid-item");
        }
        String[][] accepted = {{"100000", "EUR"}, {"0.01", "XOF"}, {null, null}, {"12", " USD "}};
        for (String[] price : accepted) {
            assertThatCode(() -> validate(withItems(item("Robe", price[0], price[1], ROBE_URL, null))))
                    .as(Arrays.toString(price)).doesNotThrowAnyException();
        }
    }

    @Test
    @Timeout(value = 1, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @DisplayName("prix à exposant extrême, nul, négatif ou à plus de deux décimales : 422 shopping-invalid-item, en moins d'une seconde")
    void rejectsExtremeOrOverPrecisePricesInBoundedTime() {
        for (String price : new String[]{"1E-300000000", "1E+300000000", "-1E+300000000", "1E+400", "1E-11", "0.001",
                "39.955", "39.9500000000001", "-1", "0", "100000.01"}) {
            assertRefusal(() -> validate(withItems(new ShoppingItemRequest("Robe", new BigDecimal(price), "EUR",
                    ROBE_URL, null))), "shopping-invalid-item");
        }
        for (String price : new String[]{"39.95", "39.950", "100000", "1E+5", "0.01"}) {
            assertThatCode(() -> validate(withItems(new ShoppingItemRequest("Robe", new BigDecimal(price), "EUR",
                    ROBE_URL, null)))).as(price).doesNotThrowAnyException();
        }
    }

    @Test
    @DisplayName("prix exact à deux décimales près : 39,950 enregistré 39,95 (échelle des centimes), jamais arrondi")
    void exactPriceIsStoredAtCentScale() {
        BidEntity bid = savedBid();
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.empty());

        gate.recordCreation(bid, withItems(item("Robe", "39.950", "EUR", ROBE_URL, null),
                item("Pull", "1E+2", "EUR", ROBE_URL, null)));

        assertThat(insertedItems()).extracting(ShoppingParcelItemEntity::getPriceAmount)
                .containsExactly(new BigDecimal("39.95"), new BigDecimal("100.00"));
    }

    @Test
    @DisplayName("devise : code ISO 4217 connu (EUR, XOF, XAF, USD acceptés ; ZZZ refusé)")
    void currencyMustBeAKnownIsoCode() {
        for (String currency : new String[]{"EUR", "XOF", "XAF", "USD", "GBP", "CAD", "CHF", "MAD"}) {
            assertThatCode(() -> validate(withItems(item("Robe", "12", currency, ROBE_URL, null)))).as(currency)
                    .doesNotThrowAnyException();
        }
        for (String currency : new String[]{"ZZZ", "ABC"}) {
            assertRefusal(() -> validate(withItems(item("Robe", "12", currency, ROBE_URL, null))),
                    "shopping-invalid-item");
        }
    }

    @Test
    @DisplayName("nom : caractères de format invisibles retirés (largeur nulle, sens d'écriture, U+FEFF) ; invisible seul : 422")
    void invisibleFormatCharactersAreRemovedFromTheName() {
        for (String name : new String[]{"\u200B\u202E", "\uFEFF \u2066\u2069 \u200F"}) {
            assertRefusal(() -> validate(withItems(item(name))), "shopping-invalid-item");
        }
        BidEntity bid = savedBid();
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.empty());

        gate.recordCreation(bid, withItems(item("Robe\u202E"), item("\uFEFFPull\u200B col\u200D rond")));

        assertThat(insertedItems()).extracting(ShoppingParcelItemEntity::getName)
                .containsExactly("Robe", "Pull col rond");
    }

    @Test
    @DisplayName("élément nul, nom absent, vide ou fait d'espaces, caractère de contrôle : 422 shopping-invalid-item")
    void rejectsNullItemAndBlankName() {
        assertRefusal(() -> validate(details(null, null, Arrays.asList(item("Robe"), null))),
                "shopping-invalid-item");
        for (String name : new String[]{null, "", "   ", " \n\t  ", "Robe\u0000midi"}) {
            assertRefusal(() -> validate(withItems(item(name))), "shopping-invalid-item");
        }
    }

    @Test
    @DisplayName("image hors bids/{expéditeur}/ (autre expéditeur, KYC, remontée de dossier) : 422 invalid-photo-key")
    void rejectsImageKeyOfAnotherSender() {
        for (String key : new String[]{"bids/" + UUID.randomUUID() + "/x.jpg", "kyc/" + SENDER + "/id.jpg",
                "bids/" + SENDER + "/../other/x.jpg", "bids/" + SENDER + "/" + "k".repeat(300)}) {
            assertRefusal(() -> validate(withItems(item("Robe", "39.95", "EUR", ROBE_URL, key))),
                    "invalid-photo-key");
        }
        assertThatCode(() -> validate(withItems(item("Robe", "39.95", "EUR", ROBE_URL,
                "bids/" + SENDER + "/" + UUID.randomUUID() + ".jpg")))).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("image déjà portée par un article ou une capture d'une autre demande vivante : 422 invalid-photo-key, rien d'écrit")
    void rejectsImageKeyUsedByAnotherLiveBid() {
        BidEntity bid = savedBid();
        String key = "bids/" + SENDER + "/robe.jpg";
        ShoppingDetailsRequest details = withItems(item("Robe", "39.95", "EUR", ROBE_URL, key));
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.empty());

        when(items.existsLiveImageOnOtherBid(key, bid.getId())).thenReturn(true);
        assertRefusal(() -> gate.recordCreation(bid, details), "invalid-photo-key");

        when(items.existsLiveImageOnOtherBid(key, bid.getId())).thenReturn(false);
        when(parcels.existsLiveCartCaptureOnOtherBid(key, bid.getId())).thenReturn(true);
        assertRefusal(() -> gate.recordCreation(bid, details), "invalid-photo-key");

        verify(parcels, never()).save(any());
        verify(items, never()).save(any());
    }

    @Test
    @DisplayName("capture du panier déjà image d'un article d'une autre demande vivante : 422 invalid-photo-key")
    void rejectsCartCaptureUsedAsAnItemImageElsewhere() {
        BidEntity bid = savedBid();
        String key = "bids/" + SENDER + "/cart.jpg";
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.empty());
        when(items.existsLiveImageOnOtherBid(key, bid.getId())).thenReturn(true);

        assertRefusal(() -> gate.recordCreation(bid, details(null, key, null)), "invalid-photo-key");
        verify(parcels, never()).save(any());
    }

    @Test
    @DisplayName("nom d'article : espaces regroupés et rognés en base ; position, prix, devise, lien et image enregistrés")
    void normalizesItemName() {
        BidEntity bid = savedBid();
        String key = "bids/" + SENDER + "/robe.jpg";
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.empty());

        gate.recordCreation(bid, withItems(item("  Robe\n  midi  ", "39.95", " EUR ", "  " + ROBE_URL + " ",
                " " + key + " ")));

        assertThat(insertedItems()).singleElement().satisfies(saved -> {
            assertThat(saved.getBidId()).isEqualTo(bid.getId());
            assertThat(saved.getPosition()).isZero();
            assertThat(saved.getName()).isEqualTo("Robe midi");
            assertThat(saved.getPriceAmount()).isEqualByComparingTo("39.95");
            assertThat(saved.getPriceCurrency()).isEqualTo("EUR");
            assertThat(saved.getProductUrl()).isEqualTo(ROBE_URL);
            assertThat(saved.getImageKey()).isEqualTo(key);
            assertThat(saved.getImagePurgedAt()).isNull();
        });
    }

    @Test
    @DisplayName("reprise : anciens articles supprimés en douceur ET détachés de leur image, nouveaux aux positions 0 et 1")
    void repriseReplacesItemsAndDetachesOldImages() {
        BidEntity bid = savedBid();
        ShoppingParcelEntity existing = new ShoppingParcelEntity(bid.getId(), "Zara", LocalDate.now().plusDays(3));
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.of(existing));
        ShoppingParcelItemEntity old0 = storedItem(bid.getId(), 0, "bids/" + SENDER + "/old0.jpg");
        ShoppingParcelItemEntity old1 = storedItem(bid.getId(), 1, "bids/" + SENDER + "/old1.jpg");
        when(items.findByBidIdOrderByPositionAsc(bid.getId())).thenReturn(List.of(old0, old1));

        gate.recordCreation(bid, withItems(item("Robe midi satinée"), item("Pull col rond")));

        for (ShoppingParcelItemEntity old : List.of(old0, old1)) {
            assertThat(old.getDeletedAt()).isNotNull();
            assertThat(old.getImageKey()).isNull();
            verify(items).save(old);
        }
        assertThat(insertedItems()).extracting(ShoppingParcelItemEntity::getPosition).containsExactly(0, 1);
        assertThat(insertedItems()).extracting(ShoppingParcelItemEntity::getName)
                .containsExactly("Robe midi satinée", "Pull col rond");
        verify(parcels).save(existing);
    }

    @Test
    @DisplayName("toString d'un article (requête et ligne) : ni nom ni lien, jamais dans un journal")
    void toStringNeverShowsNameNorUrl() {
        ShoppingItemRequest request = item("Robe midi satinée", "39.95", "EUR", ROBE_URL,
                "bids/" + SENDER + "/robe.jpg");
        ShoppingParcelItemEntity row = storedItem(UUID.randomUUID(), 3, "bids/" + SENDER + "/robe.jpg");

        assertThat(request.toString()).doesNotContain("Robe", "zara", "bids/").contains("priced=true", "image=true");
        assertThat(item("Robe", null, null, ROBE_URL, null).toString()).contains("priced=false", "image=false");
        assertThat(row.toString()).doesNotContain("Ancien", "zara", "bids/").contains("position=3");
    }

    // ── Quantité et précisions (lot 2c) ──────────────────────────────────────

    private static ShoppingItemRequest item(String name, Integer quantity, String options) {
        return new ShoppingItemRequest(name, new BigDecimal("39.95"), "EUR", ROBE_URL, null, quantity, options);
    }

    @Test
    @DisplayName("quantité 3 et précisions avec espace de largeur nulle et retour à la ligne : 3 et « M , bleu marine » en base (format retiré, blancs regroupés)")
    void storesQuantityAndOptions() {
        BidEntity bid = savedBid();
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.empty());

        gate.recordCreation(bid, withItems(item("Robe midi satinée", 3, " M ,\u200B bleu\n marine ")));

        assertThat(insertedItems()).singleElement().satisfies(saved -> {
            assertThat(saved.getQuantity()).isEqualTo(3);
            assertThat(saved.getOptions()).isEqualTo("M , bleu marine");
        });
    }

    @Test
    @DisplayName("corps du build #952 (sans quantité ni précisions) : accepté, quantité 1 et précisions nulles")
    void legacyItemWithoutQuantityGetsOne() {
        ShoppingItemRequest legacy = new ShoppingItemRequest("Robe midi satinée", new BigDecimal("39.95"), "EUR",
                ROBE_URL, null);
        assertThat(legacy.quantity()).isNull();
        assertThat(legacy.options()).isNull();
        assertThatCode(() -> validate(withItems(legacy))).doesNotThrowAnyException();

        BidEntity bid = savedBid();
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.empty());
        gate.recordCreation(bid, withItems(legacy));

        assertThat(insertedItems()).singleElement().satisfies(saved -> {
            assertThat(saved.getQuantity()).isEqualTo(1);
            assertThat(saved.getOptions()).isNull();
        });
    }

    @Test
    @DisplayName("quantité 0, 100 ou -1 : 422 shopping-invalid-item, contrôlée avant le lien ; 1 et 99 acceptées")
    void rejectsQuantityOutOfRange() {
        for (int quantity : new int[]{0, 100, -1, Integer.MIN_VALUE, Integer.MAX_VALUE}) {
            assertRefusal(() -> validate(withItems(item("Robe", quantity, null))), "shopping-invalid-item");
            // Contrôlée juste après le prix, avant le lien : un lien invalide à côté ne change pas le code.
            assertRefusal(() -> validate(withItems(new ShoppingItemRequest("Robe", null, null, "http://zara.com/a",
                    null, quantity, null))), "shopping-invalid-item");
        }
        for (int quantity : new int[]{1, 99}) {
            assertThatCode(() -> validate(withItems(item("Robe", quantity, null)))).as("quantité " + quantity)
                    .doesNotThrowAnyException();
        }
    }

    @Test
    @DisplayName("précisions de 121 caractères après nettoyage : 422 shopping-invalid-item ; 120 acceptées, même entourées de blancs et de format")
    void rejectsOptionsOverHundredTwenty() {
        assertRefusal(() -> validate(withItems(item("Robe", 1, "a".repeat(121)))), "shopping-invalid-item");
        assertRefusal(() -> validate(withItems(item("Robe", 1, "a".repeat(60) + "   " + "b".repeat(60)))),
                "shopping-invalid-item");
        // Contrôlées avant le lien, comme la quantité.
        assertRefusal(() -> validate(withItems(new ShoppingItemRequest("Robe", null, null, "http://zara.com/a",
                null, 1, "a".repeat(121)))), "shopping-invalid-item");

        String hundredTwenty = "a".repeat(120);
        BidEntity bid = savedBid();
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.empty());
        gate.recordCreation(bid, withItems(item("Robe", 1, "  \u200B" + hundredTwenty + "\uFEFF \n")));

        assertThat(insertedItems()).singleElement().extracting(ShoppingParcelItemEntity::getOptions)
                .isEqualTo(hundredTwenty);
    }

    @Test
    @DisplayName("précisions vides, faites de blancs ou de caractères invisibles : enregistrées nulles")
    void blankOptionsStoredAsNull() {
        BidEntity bid = savedBid();
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.empty());

        gate.recordCreation(bid, withItems(item("Robe", 2, "  \u200B  "), item("Pull", 1, ""),
                item("Jupe", 1, " \n\t ")));

        assertThat(insertedItems()).extracting(ShoppingParcelItemEntity::getOptions).containsExactly(null, null, null);
        assertThat(insertedItems()).extracting(ShoppingParcelItemEntity::getQuantity).containsExactly(2, 1, 1);
    }

    @Test
    @DisplayName("précisions porteuses d'un caractère de contrôle : 422 shopping-invalid-item")
    void rejectsOptionsWithControlCharacter() {
        for (String options : new String[]{"M\u0007", "M\u0000bleu", "\u001Bbleu"}) {
            assertRefusal(() -> validate(withItems(item("Robe", 1, options))), "shopping-invalid-item");
        }
    }

    @Test
    @DisplayName("reprise : les nouvelles lignes portent leurs quantité et précisions, les anciennes sont retirées")
    void repriseReplacesQuantityAndOptions() {
        BidEntity bid = savedBid();
        ShoppingParcelEntity existing = new ShoppingParcelEntity(bid.getId(), "Zara", LocalDate.now().plusDays(3));
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.of(existing));
        ShoppingParcelItemEntity old = storedItem(bid.getId(), 0, null);
        old.setQuantity(5);
        old.setOptions("S, noir");
        when(items.findByBidIdOrderByPositionAsc(bid.getId())).thenReturn(List.of(old));

        gate.recordCreation(bid, withItems(item("Robe midi satinée", 2, "M, bleu"),
                item("Robe midi satinée", 1, "L, bleu")));

        assertThat(old.getDeletedAt()).isNotNull();
        assertThat(insertedItems()).extracting(ShoppingParcelItemEntity::getQuantity).containsExactly(2, 1);
        assertThat(insertedItems()).extracting(ShoppingParcelItemEntity::getOptions)
                .containsExactly("M, bleu", "L, bleu");
    }

    @Test
    @DisplayName("toString (requête et ligne) : ni nom ni précisions ; la requête dit la quantité")
    void toStringHidesOptions() {
        ShoppingItemRequest request = item("Robe midi satinée", 3, "M, bleu, pour Awa");
        ShoppingParcelItemEntity row = storedItem(UUID.randomUUID(), 0, null);
        row.setOptions("M, bleu, pour Awa");

        assertThat(request.toString()).doesNotContain("Robe", "Awa", "bleu", "zara").contains("quantity=3");
        assertThat(item("Robe", null, null).toString()).contains("quantity=null");
        assertThat(row.toString()).doesNotContain("Awa", "bleu", "Ancien");
    }

    @Test
    @DisplayName("reprise en colis ordinaire : articles retirés et détachés, fiche supprimée")
    void ordinaryRepriseRemovesItems() {
        BidEntity bid = savedBid();
        ShoppingParcelEntity existing = new ShoppingParcelEntity(bid.getId(), "Zara", LocalDate.now().plusDays(3));
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.of(existing));
        ShoppingParcelItemEntity old = storedItem(bid.getId(), 0, "bids/" + SENDER + "/old.jpg");
        when(items.findByBidIdOrderByPositionAsc(bid.getId())).thenReturn(List.of(old));

        gate.recordCreation(bid, null);

        assertThat(old.getDeletedAt()).isNotNull();
        assertThat(old.getImageKey()).isNull();
        verify(items).save(old);
        assertThat(existing.getDeletedAt()).isNotNull();
    }
}
