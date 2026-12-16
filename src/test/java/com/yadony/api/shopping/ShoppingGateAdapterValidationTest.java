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
            new ShoppingMerchantCatalog(new DefaultResourceLoader()));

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
                items, mock(ShoppingViewService.class), new ShoppingMerchantCatalog(new DefaultResourceLoader()));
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
                mock(ShoppingViewService.class), new ShoppingMerchantCatalog(new DefaultResourceLoader()))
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
}
