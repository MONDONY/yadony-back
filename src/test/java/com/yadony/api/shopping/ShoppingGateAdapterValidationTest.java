package com.yadony.api.shopping;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.matching.dto.ShoppingDetailsRequest;
import com.yadony.api.matching.dto.ShoppingItemRequest;
import com.yadony.api.payments.cash.PaymentMethod;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Règles de création ajoutées au lot 3 : seul l'expéditeur commande ({@code purchaser}), date de livraison dans la
 * fenêtre des boutiques (lot 4 : jamais avant la fin du délai, quelle que soit la boutique), et boutique de chaque article
 * enregistrée (nulle hors vitrine). Lot 4 : espèces à la livraison acceptées, sauf interrupteur éteint ou trajet avec
 * magasin d'arrivée.
 */
@DisplayName("Création d'un achat en ligne, lots 3 et 4 : acheteur, espèces, fin du délai, boutique des articles")
class ShoppingGateAdapterValidationTest {

    private static final UUID SENDER = UUID.randomUUID();
    private static final BigDecimal VALUE = new BigDecimal("40");
    private static final String ROBE_URL = "https://www.zara.com/fr/fr/robe-midi-p02731.html";

    private final ShoppingParcelRepository parcels = mock(ShoppingParcelRepository.class);
    private final ShoppingParcelItemRepository items = mock(ShoppingParcelItemRepository.class);
    private final ShoppingGateAdapter gate = new ShoppingGateAdapter(
            new ShoppingProperties(true, 2, 60, 30, 10, 25, false, true), parcels, items, mock(ShoppingViewService.class),
            new ShoppingMerchantCatalog(new DefaultResourceLoader()), uid -> true);

    private static LocalDate today() {
        return LocalDate.now(ZoneOffset.UTC);
    }

    private static AnnouncementEntity planeTrip(int departInDays) {
        AnnouncementEntity trip = new AnnouncementEntity();
        trip.setTransportMode(TransportMode.PLANE);
        trip.setDepartureDate(today().plusDays(departInDays));
        return trip;
    }

    private static ShoppingItemRequest item(String merchantCode) {
        return new ShoppingItemRequest("Robe midi", new BigDecimal("39.95"), "EUR", ROBE_URL, null, merchantCode);
    }

    private static ShoppingDetailsRequest details(String merchantCode, int deliveryInDays, String purchaser,
                                                  List<ShoppingItemRequest> selection) {
        return new ShoppingDetailsRequest(merchantCode, "Boutique", today().plusDays(deliveryInDays), null, null,
                selection, purchaser);
    }

    private static ShoppingDetailsRequest zara(int deliveryInDays) {
        return details("zara", deliveryInDays, null, List.of(item(null)));
    }

    private void validate(ShoppingDetailsRequest details, PaymentMethod paymentMethod) {
        gate.validateCreation(planeTrip(40), details, VALUE, SENDER, paymentMethod);
    }

    private static void assertRefusal(ThrowingCallable call, String code) {
        assertThatThrownBy(call).as(code).isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
            assertThat(e.getErrorCode()).isEqualTo(code);
        });
    }

    @Test
    @DisplayName("acheteur absent, vide ou SENDER (casse indifférente) : accepté ; TRAVELER ou toute autre valeur : 422 shopping-purchaser-not-supported")
    void onlyTheSenderCanPurchase() {
        assertThatCode(() -> validate(details("zara", 7, null, List.of(item(null))), PaymentMethod.STRIPE))
                .doesNotThrowAnyException();
        assertThatCode(() -> validate(details("zara", 7, "SENDER", List.of(item("zara"))), PaymentMethod.STRIPE))
                .doesNotThrowAnyException();
        assertRefusal(() -> validate(details("zara", 7, "TRAVELER", List.of(item("zara"))), PaymentMethod.STRIPE),
                "shopping-purchaser-not-supported");
        assertThatCode(() -> validate(details("zara", 7, "sender", List.of(item("zara"))), PaymentMethod.STRIPE))
                .doesNotThrowAnyException();
        assertThatCode(() -> validate(details("zara", 7, "", List.of(item("zara"))), PaymentMethod.STRIPE))
                .doesNotThrowAnyException();
        assertRefusal(() -> validate(details("zara", 7, "traveler", List.of(item("zara"))), PaymentMethod.STRIPE),
                "shopping-purchaser-not-supported");
        assertRefusal(() -> validate(details("zara", 7, "OTHER", List.of(item("zara"))), PaymentMethod.STRIPE),
                "shopping-purchaser-not-supported");
    }

    @Test
    @DisplayName("acheteur vide : n'est pas le marqueur d'un build du lot 3, Zara à J+7 sans code d'article reste accepté")
    void blankPurchaserIsNotALot3Marker() {
        assertThatCode(() -> validate(details("zara", 7, "  ", List.of(item(null))), PaymentMethod.STRIPE))
                .doesNotThrowAnyException();
    }

    private ShoppingGateAdapter gate(boolean cashAllowed) {
        return new ShoppingGateAdapter(new ShoppingProperties(true, 2, 60, 30, 10, 25, false, cashAllowed), parcels,
                items, mock(ShoppingViewService.class), new ShoppingMerchantCatalog(new DefaultResourceLoader()),
                uid -> true);
    }

    @Test
    @DisplayName("espèces à la livraison autorisées (lot 4) : acceptées comme la carte et le Mobile Money")
    void cashIsAcceptedWhenAllowed() {
        assertThatCode(() -> validate(zara(7), PaymentMethod.CASH)).doesNotThrowAnyException();
        assertThatCode(() -> validate(zara(7), PaymentMethod.STRIPE)).doesNotThrowAnyException();
        assertThatCode(() -> validate(zara(7), PaymentMethod.MOBILE_MONEY)).doesNotThrowAnyException();
        assertThat(gate.cashAllowed()).isTrue();
    }

    @Test
    @DisplayName("interrupteur cash-allowed éteint : espèces refusées (422 shopping-cash-not-allowed), carte acceptée")
    void cashIsRefusedWhenSwitchedOff() {
        ShoppingGateAdapter off = gate(false);

        assertThat(off.cashAllowed()).isFalse();
        assertRefusal(() -> off.validateCreation(planeTrip(40), zara(7), VALUE, SENDER, PaymentMethod.CASH),
                "shopping-cash-not-allowed");
        assertThatCode(() -> off.validateCreation(planeTrip(40), zara(7), VALUE, SENDER, PaymentMethod.STRIPE))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("trajet avec magasin d'arrivée : espèces refusées (un magasinier remettrait le colis), carte acceptée")
    void cashIsRefusedOnAnArrivalStoreTrip() {
        AnnouncementEntity storeTrip = planeTrip(40);
        storeTrip.setArrivalStoreId(UUID.randomUUID());

        assertRefusal(() -> gate.validateCreation(storeTrip, zara(7), VALUE, SENDER, PaymentMethod.CASH),
                "shopping-cash-not-allowed");
        assertThatCode(() -> gate.validateCreation(storeTrip, zara(7), VALUE, SENDER, PaymentMethod.STRIPE))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("lot 4, fin du délai : Shein (7-14) à J+3 et J+7 refusées (shopping-delivery-fixed), à J+14 acceptée")
    void deliveryBeforeTheEndIsRefused() {
        assertRefusal(() -> validate(details("shein", 3, null, List.of(item(null))), PaymentMethod.STRIPE),
                "shopping-delivery-fixed");
        assertRefusal(() -> validate(details("shein", 7, null, List.of(item(null))), PaymentMethod.STRIPE),
                "shopping-delivery-fixed");
        assertThatCode(() -> validate(details("shein", 14, null, List.of(item(null))), PaymentMethod.STRIPE))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("la boutique d'un article compte : Zara + article Shein à J+7 refusé, la plus lente (fin J+14) l'emporte")
    void itemMerchantCodesCount() {
        assertRefusal(() -> validate(details("zara", 7, null, List.of(item("shein"))), PaymentMethod.STRIPE),
                "shopping-delivery-fixed");
        assertThatCode(() -> validate(details("zara", 14, null, List.of(item("shein"))), PaymentMethod.STRIPE))
                .doesNotThrowAnyException();
    }

    // ── Boutique déduite du lien des articles (D12) : jamais crue sur parole ─

    private static final String ALIEXPRESS_URL = "https://fr.aliexpress.com/item/1005006.html";

    private static ShoppingItemRequest item(String merchantCode, String productUrl) {
        return new ShoppingItemRequest("Montre", new BigDecimal("12.00"), "EUR", productUrl, null, merchantCode);
    }

    /**
     * Fin de la fenêtre retenue par le back : {@code atEnd} (livraison à la fin) acceptée, {@code beforeEnd} (plus d'un
     * jour avant la fin) refusée en date fixe, la fin dans {@code deliveryDate}. Trajet à J+40, marge de 2 jours.
     */
    private void assertWindowEnd(ShoppingDetailsRequest atEnd, ShoppingDetailsRequest beforeEnd, int end) {
        assertThatCode(() -> validate(atEnd, PaymentMethod.STRIPE)).as("fin J+" + end).doesNotThrowAnyException();
        assertThatThrownBy(() -> validate(beforeEnd, PaymentMethod.STRIPE)).as("avant la fin J+" + end)
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo("shopping-delivery-fixed");
                    assertThat(e.getProperties()).containsEntry("deliveryDate", today().plusDays(end).toString());
                });
    }

    @Test
    @DisplayName("Amazon déclaré, article AliExpress (corps d'un ancien build, sans purchaser) : fenêtre AliExpress (fin J+35), J+5 refusé")
    void declaredMerchantCannotHideTheShopOfTheLinks() {
        assertWindowEnd(details("amazon", 35, null, List.of(item(null, ALIEXPRESS_URL))),
                details("amazon", 5, null, List.of(item(null, ALIEXPRESS_URL))), 35);
        // Build du lot 3 : le code de l'article ne fait pas foi non plus.
        assertWindowEnd(details("amazon", 35, "SENDER", List.of(item("amazon", ALIEXPRESS_URL))),
                details("amazon", 5, "SENDER", List.of(item("amazon", ALIEXPRESS_URL))), 35);
        // Un seul article lent suffit, même au milieu d'articles Amazon.
        List<ShoppingItemRequest> mixed = List.of(item(null, "https://www.amazon.fr/dp/B0C1"),
                item(null, ALIEXPRESS_URL), item(null, "https://www.amazon.fr/dp/B0C2"));
        assertWindowEnd(details("amazon", 35, null, mixed), details("amazon", 33, null, mixed), 35);
    }

    @Test
    @DisplayName("code déclaré sans article (capture du panier seule) : fenêtre inchangée, Amazon à J+5 accepté, J+3 refusé")
    void declaredCodeWithoutItemsIsUnchanged() {
        String capture = "bids/" + SENDER + "/1700000000_cart.jpg";
        assertWindowEnd(new ShoppingDetailsRequest("amazon", "Amazon", today().plusDays(5), null, capture),
                new ShoppingDetailsRequest("amazon", "Amazon", today().plusDays(3), null, capture), 5);
    }

    @Test
    @DisplayName("sous-domaines et domaine nu reconnus (m., www., sans sous-domaine, majuscules, point final) : fenêtre AliExpress")
    void subdomainsOfAShopAreRecognised() {
        for (String url : List.of("https://m.aliexpress.com/item/1.html", "https://aliexpress.com/item/1.html",
                "https://www.aliexpress.com/item/1.html", "HTTPS://FR.ALIEXPRESS.COM/item/1.html",
                "https://fr.aliexpress.com./item/1.html", "https://a.aliexpress.com:443/_mKx1")) {
            assertRefusal(() -> validate(details("amazon", 5, null, List.of(item(null, url))), PaymentMethod.STRIPE),
                    "shopping-delivery-fixed");
        }
    }

    @Test
    @DisplayName("faux amis jamais reconnus (zara.com.evil.example, evilzara.com, aliexpress.com.evil.example...) : fenêtre du code déclaré")
    void lookAlikeHostsAreNeverRecognised() {
        // Amazon (fin J+5) : reconnus comme Zara (J+7) ou AliExpress (J+35), ces liens feraient refuser J+5.
        for (String url : List.of("https://zara.com.evil.example/robe", "https://evilzara.com/robe",
                "https://www.zara.com.evil.example/robe", "https://aliexpress.com.evil.example/item/1.html",
                "https://evilaliexpress.com/item/1.html", "https://aliexpress.co/item/1.html",
                "https://shop.example/www.aliexpress.com/item/1.html", "https://shop.example/?u=https://fr.aliexpress.com/")) {
            assertThatCode(() -> validate(details("amazon", 5, null, List.of(item(null, url))), PaymentMethod.STRIPE))
                    .as(url).doesNotThrowAnyException();
        }
    }

    @Test
    @DisplayName("ancien build sans code : « Autre site » reste (J+25), un article AliExpress allonge à J+35, jamais l'inverse")
    void noDeclaredCodeKeepsTheUnknownSite() {
        // Article reconnu plus rapide (Zara) : « Autre site » (J+25) n'est jamais raccourci.
        assertWindowEnd(details(null, 25, null, List.of(item(null))), details(null, 23, null, List.of(item(null))), 25);
        // Article reconnu plus lent (AliExpress) : la plus lente l'emporte.
        assertWindowEnd(details(null, 35, null, List.of(item(null, ALIEXPRESS_URL))),
                details(null, 25, null, List.of(item(null, ALIEXPRESS_URL))), 35);
        // Article d'un site hors vitrine, aucun code : « Autre site », comme avant.
        assertWindowEnd(details(null, 25, null, List.of(item(null, "https://www.nike.com/fr/t/air"))),
                details(null, 23, null, List.of(item(null, "https://www.nike.com/fr/t/air"))), 25);
    }

    @Test
    @DisplayName("code déclaré et article d'un site hors vitrine (ancien build) : fenêtre du code déclaré, comme avant")
    void unknownLinkWithADeclaredCodeIsUnchanged() {
        assertWindowEnd(details("zara", 7, null, List.of(item(null, "https://www.nike.com/fr/t/air"))),
                details("zara", 5, null, List.of(item(null, "https://www.nike.com/fr/t/air"))), 7);
    }

    // ── Nom de la boutique montré au voyageur (D5) ───────────────────────────

    private static ShoppingDetailsRequest named(String merchantName) {
        return new ShoppingDetailsRequest("zara", merchantName, today().plusDays(7), null, null, List.of(item(null)),
                null);
    }

    @Test
    @DisplayName("D5 : nom de boutique porteur d'un caractère de contrôle ou fait d'invisibles : 422 validation (merchantName), rien d'écrit")
    void merchantNameWithControlCharactersIsRefused() {
        for (String name : List.of("Zara\u0000", "Za\u0007ra", "\u200B\u202E\uFEFF")) {
            assertThatThrownBy(() -> validate(named(name), PaymentMethod.STRIPE)).as(name)
                    .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                        assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                        assertThat(e.getErrorCode()).isEqualTo("validation");
                        assertThat(e.getProperties()).extractingByKey("violations")
                                .isEqualTo(java.util.Map.of("merchantName", "invalid"));
                    });
        }
        verify(parcels, org.mockito.Mockito.never()).save(any());
    }

    @Test
    @DisplayName("D5 : nom de boutique enregistré sans caractères de format (renversement de sens, largeur nulle), blancs regroupés")
    void merchantNameIsStoredCleaned() {
        assertThatCode(() -> validate(named("\u202EZa\u200Bra  Home\uFEFF"), PaymentMethod.STRIPE))
                .doesNotThrowAnyException();
        BidEntity bid = new BidEntity();
        ReflectionTestUtils.setField(bid, "id", UUID.randomUUID());
        bid.setSenderId(SENDER);
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.empty());

        gate.recordCreation(bid, named("\u202EZa\u200Bra  Home\uFEFF"));

        ArgumentCaptor<ShoppingParcelEntity> parcel = ArgumentCaptor.forClass(ShoppingParcelEntity.class);
        verify(parcels).save(parcel.capture());
        assertThat(parcel.getValue().getMerchantName()).isEqualTo("Zara Home");
    }

    @Test
    @DisplayName("« Autre site » (aucun code) : date figée à J+25, une autre date répond shopping-delivery-fixed")
    void unknownMerchantHasAFixedDate() {
        assertRefusal(() -> validate(details(null, 12, null, List.of(item(null))), PaymentMethod.STRIPE),
                "shopping-delivery-fixed");
        assertThatCode(() -> validate(details(null, 25, null, List.of(item(null))), PaymentMethod.STRIPE))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("date fixe (« Autre site », J+25) : J+24 accepté (vue de la veille, passage de minuit), J+30 accepté (plus tard est sûr), J+23 refusé")
    void fixedDateAcceptsLaterAndTheDayBefore() {
        assertThatCode(() -> validate(details(null, 24, "SENDER", List.of(item(null))), PaymentMethod.STRIPE))
                .doesNotThrowAnyException();
        assertThatCode(() -> validate(details(null, 30, "SENDER", List.of(item(null))), PaymentMethod.STRIPE))
                .doesNotThrowAnyException();
        assertRefusal(() -> validate(details(null, 23, "SENDER", List.of(item(null))), PaymentMethod.STRIPE),
                "shopping-delivery-fixed");
        // Temu (10-25) : même règle
        assertThatCode(() -> validate(details("temu", 26, "SENDER", List.of(item("temu"))), PaymentMethod.STRIPE))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("enregistrement : acheteur SENDER, boutique de chaque article gardée si connue de la vitrine, nulle sinon")
    void recordCreationStoresPurchaserAndItemMerchant() {
        BidEntity bid = new BidEntity();
        ReflectionTestUtils.setField(bid, "id", UUID.randomUUID());
        bid.setSenderId(SENDER);
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.empty());

        gate.recordCreation(bid, details("zara", 5, null, List.of(item("zara"), item("site-inconnu"), item(null))));

        ArgumentCaptor<ShoppingParcelEntity> parcel = ArgumentCaptor.forClass(ShoppingParcelEntity.class);
        verify(parcels).save(parcel.capture());
        assertThat(parcel.getValue().getPurchaser()).isEqualTo("SENDER");
        ArgumentCaptor<ShoppingParcelItemEntity> rows = ArgumentCaptor.forClass(ShoppingParcelItemEntity.class);
        verify(items, atLeastOnce()).save(rows.capture());
        assertThat(rows.getAllValues()).extracting(ShoppingParcelItemEntity::getMerchantCode)
                .containsExactly("zara", null, null);
    }

    @Test
    @DisplayName("formulaire classique : le réglage classic-path-enabled est lu par le port")
    void classicPathFlagIsExposed() {
        assertThat(gate.classicPathEnabled()).isFalse();
        assertThat(new ShoppingGateAdapter(new ShoppingProperties(true, 2, 60, 30, 10, 25, true, true), parcels, items,
                mock(ShoppingViewService.class), new ShoppingMerchantCatalog(new DefaultResourceLoader()), uid -> true)
                .classicPathEnabled()).isTrue();
        verify(parcels, org.mockito.Mockito.never()).save(any());
    }

    // ── Saisie libre toujours prudente pour un build du lot 3 (fix round 1) ─

    @Test
    @DisplayName("build du lot 3 (purchaser présent), bloc sans code : « Autre site » 10-25 (lent), J+5 et J+12 refusés en date fixe, J+25 accepté")
    void lot3BlockWithoutCodeIsAnUnknownSite() {
        assertRefusal(() -> validate(details(null, 5, "SENDER", List.of(item(null))), PaymentMethod.STRIPE),
                "shopping-delivery-fixed");
        assertRefusal(() -> validate(details(null, 12, "SENDER", List.of(item(null))), PaymentMethod.STRIPE),
                "shopping-delivery-fixed");
        assertThatCode(() -> validate(details(null, 25, "SENDER", List.of(item(null))), PaymentMethod.STRIPE))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("requête avec codes : Zara + un article sans code = « Autre site » lent : J+5 et J+12 refusés en date fixe")
    void lot3ItemWithoutCodeIsAnUnknownSite() {
        assertRefusal(() -> validate(details("zara", 5, null, List.of(item("zara"), item(null))),
                PaymentMethod.STRIPE), "shopping-delivery-fixed");
        assertRefusal(() -> validate(details("zara", 12, null, List.of(item("zara"), item(null))),
                PaymentMethod.STRIPE), "shopping-delivery-fixed");
        assertRefusal(() -> validate(details("zara", 5, "SENDER", List.of(item(null))), PaymentMethod.STRIPE),
                "shopping-delivery-fixed");
    }

    @Test
    @DisplayName("ancien corps (build 1188 : ni purchaser ni code d'article) : Zara à la fin du délai (J+7) toujours accepté")
    void legacyBodyKeepsTheBlockMerchantOnly() {
        assertThatCode(() -> validate(details("zara", 7, null, List.of(item(null), item(null))),
                PaymentMethod.STRIPE)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("dernier jour annoncé par l'accueil Shopping : la demande de ce jour-là passe, un départ la veille est refusé")
    void theLastOrderDayOfEachShopIsAccepted() {
        ShoppingMerchantCatalog catalog = new ShoppingMerchantCatalog(new DefaultResourceLoader());
        for (var delay : gate.shopDelays()) {
            // Départ dont le dernier jour pour commander est aujourd'hui : marge de 2 jours, puis le délai maximum.
            int departure = gate.minDaysBeforeDeparture() + delay.maxDays();
            String url = catalog.byCode(delay.merchantCode()).map(m -> m.startUrl() + "article-1")
                    .orElse("https://boutique-inconnue.fr/article-1");
            ShoppingDetailsRequest order = details(delay.merchantCode(), delay.maxDays(), null,
                    List.of(item(delay.merchantCode(), url)));

            assertThatCode(() -> gate.validateCreation(planeTrip(departure), order, VALUE, SENDER,
                    PaymentMethod.STRIPE)).as(delay.merchantCode()).doesNotThrowAnyException();
            assertRefusal(() -> gate.validateCreation(planeTrip(departure - 1), order, VALUE, SENDER,
                    PaymentMethod.STRIPE), "shopping-delivery-too-late");
        }
    }
}
