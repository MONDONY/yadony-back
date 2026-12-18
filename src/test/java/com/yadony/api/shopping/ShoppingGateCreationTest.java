package com.yadony.api.shopping;

import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.matching.dto.ShoppingDetailsRequest;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Règles de création d'un colis achat en ligne que le parcours HTTP ne couvre pas : un trajet de société avec un magasin
 * de départ est refusé (la réception en magasin n'est pas dans ce lot : l'achat serait livré chez le voyageur alors que
 * le trajet prévoit une remise au magasin), et la preuve du panier est obligatoire et contrôlée avant toute écriture :
 * capture de l'expéditeur ou articles de la sélection ({@link ShoppingGateAdapterItemsTest}) ; un lien HTTPS reste
 * contrôlé mais ne suffit plus seul (lot 2b).
 */
@DisplayName("Création d'un colis achat en ligne : règles du port")
class ShoppingGateCreationTest {

    private static final UUID SENDER = UUID.randomUUID();
    private static final BigDecimal VALUE = new BigDecimal("40");
    private static final String CART_URL = "https://www.zara.com/fr/fr/shop/cart";

    private final ShoppingParcelRepository parcels = mock(ShoppingParcelRepository.class);
    private final ShoppingParcelItemRepository items = mock(ShoppingParcelItemRepository.class);
    private final ShoppingViewService viewService = mock(ShoppingViewService.class);
    private final ShoppingGateAdapter gate =
            new ShoppingGateAdapter(new ShoppingProperties(true, 2, 60, 30, 10, 25, true, true), parcels, items, viewService,
                    new ShoppingMerchantCatalog(new DefaultResourceLoader()), uid -> true);

    /** Capture du panier de l'expéditeur : depuis le lot 2b, la preuve qui accompagne un lien (un lien seul ne suffit plus). */
    private static final String OWN_CAPTURE = "bids/" + SENDER + "/1700000000_cart.jpg";

    private static AnnouncementEntity planeTrip() {
        AnnouncementEntity trip = new AnnouncementEntity();
        trip.setTransportMode(TransportMode.PLANE);
        trip.setDepartureDate(LocalDate.now(ZoneOffset.UTC).plusDays(10));
        return trip;
    }

    private static ShoppingDetailsRequest details() {
        return details(CART_URL, OWN_CAPTURE);
    }

    private static ShoppingDetailsRequest details(String cartUrl, String cartCaptureKey) {
        return new ShoppingDetailsRequest("zara", "Zara", LocalDate.now(ZoneOffset.UTC).plusDays(7), cartUrl,
                cartCaptureKey);
    }

    private static void assertRefusal(ThrowingCallable call, HttpStatus status, String code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(status);
            assertThat(e.getErrorCode()).isEqualTo(code);
        });
    }

    private void validate(ShoppingDetailsRequest details) {
        gate.validateCreation(planeTrip(), details, VALUE, SENDER, PaymentMethod.STRIPE);
    }

    @Test
    @DisplayName("magasin de départ : 422 shopping-store-trip-not-supported, avant toute écriture")
    void tripWithADepartureStoreIsRefused() {
        AnnouncementEntity trip = planeTrip();
        trip.setDepartureStoreId(UUID.randomUUID());

        assertRefusal(() -> gate.validateCreation(trip, details(), VALUE, SENDER,
                PaymentMethod.STRIPE),
                HttpStatus.UNPROCESSABLE_ENTITY, "shopping-store-trip-not-supported");
        verifyNoInteractions(parcels, items, viewService);
    }

    @Test
    @DisplayName("magasin d'arrivée seul : la réception reste chez le voyageur, la création passe")
    void tripWithAnArrivalStoreOnlyIsAccepted() {
        AnnouncementEntity trip = planeTrip();
        trip.setArrivalStoreId(UUID.randomUUID());

        assertThatCode(() -> gate.validateCreation(trip, details(), VALUE, SENDER, PaymentMethod.STRIPE))
                .doesNotThrowAnyException();
    }

    // ── Preuve du panier ─────────────────────────────────────────────────────

    @Test
    @DisplayName("ni lien ni capture (absents ou vides) : 422 shopping-cart-proof-required, rien de lu ni d'écrit")
    void cartProofIsRequired() {
        assertRefusal(() -> validate(details(null, null)), HttpStatus.UNPROCESSABLE_ENTITY,
                "shopping-cart-proof-required");
        assertRefusal(() -> validate(details("  ", "")), HttpStatus.UNPROCESSABLE_ENTITY,
                "shopping-cart-proof-required");
        verifyNoInteractions(parcels, items, viewService);
    }

    @Test
    @DisplayName("lien du panier en HTTPS avec un hôte, joint à une capture : accepté (seul, il ne suffit plus : lot 2b)")
    void httpsCartUrlWithACaptureIsAccepted() {
        assertThatCode(() -> validate(details(CART_URL, OWN_CAPTURE))).doesNotThrowAnyException();
        assertThatCode(() -> validate(details("  HTTPS://fr.shein.com/cart?x=1  ", OWN_CAPTURE)))
                .doesNotThrowAnyException();
        assertRefusal(() -> validate(details(CART_URL, null)), HttpStatus.UNPROCESSABLE_ENTITY,
                "shopping-cart-proof-required");
    }

    @Test
    @DisplayName("liens réels de marchands : underscore dans l'hôte, crochets ou accolades non encodés, IDN, port, « @ » dans le chemin : acceptés")
    void realMerchantLinksAreAccepted() {
        for (String url : new String[]{"https://my_shop.example.com/cart",
                "https://www.shein.com/cart?items[0]=12&items[1]=13", "https://shop.test/p/{sku}|x",
                "https://bücher.example/warenkorb", "https://shop.test:8443/cart", "HtTpS://SHOP.TEST/CART",
                "https://[2001:db8::1]:443/cart", "https://www.zara.com/@zara/cart"}) {
            assertThatCode(() -> validate(details(url, OWN_CAPTURE))).as(url).doesNotThrowAnyException();
        }
    }

    @Test
    @DisplayName("lien du panier non HTTPS, sans hôte, avec un espace ou un contrôle, trop long, avec identifiants ou fragment : 422 shopping-invalid-cart-url")
    void invalidCartUrlsAreRefused() {
        for (String url : new String[]{"http://www.zara.com/cart", "javascript:alert(1)", "www.zara.com/cart",
                "https://", "https://exa mple.com/cart", "ftp://zara.com/cart", "data:text/html,<b>x</b>",
                "https:///cart", "https://user@/cart", "https://:443/cart", "https://[/cart", "https://[]/cart", "https://shop.test/a\tb",
                "https://shop.test/a\u00A0b", "https://shop.test/" + "a".repeat(500),
                // Lien servi au voyageur : un identifiant dans l'autorité maquille l'hôte affiché (hôte réel
                // evil.example), un fragment peut cacher la fin du lien.
                "https://www.zara.com@evil.example/cart", "https://u:p@shop.test/cart", "https://@shop.test/cart",
                "https://shop.test:8443/cart#top", "https://shop.test/cart#",
                // Contre-oblique : lu comme « / » par le navigateur, qui verrait alors l'hôte evil.example.
                "https://\\/www.dhl.com@evil.example/", "https://\\evil.example/", "https://shop.test\\@evil.example/",
                // Caractères de format invisibles (renversement de sens, largeur nulle, BOM) : hôte affiché déguisé.
                "https://shop.test/\u202Egpj.cart", "https://www.zara\u200B.com/cart", "https://\uFEFFshop.test/cart"}) {
            assertRefusal(() -> validate(details(url, OWN_CAPTURE)), HttpStatus.UNPROCESSABLE_ENTITY,
                    "shopping-invalid-cart-url");
        }
    }

    @Test
    @DisplayName("capture du panier seule, sous bids/{expéditeur}/ : acceptée")
    void ownCaptureKeyAloneIsAccepted() {
        assertThatCode(() -> validate(details(null, "bids/" + SENDER + "/1700000000_cart.jpg")))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("capture d'un autre, hors bids/, remontée de dossier ou trop longue : 422 invalid-photo-key")
    void foreignCaptureKeysAreRefused() {
        for (String key : new String[]{"bids/" + UUID.randomUUID() + "/cart.jpg", "kyc/" + SENDER + "/id.jpg",
                "tracking/" + SENDER + "/a.jpg", "bids/" + SENDER + "/../other/cart.jpg",
                "bids/" + SENDER + "/" + "k".repeat(300)}) {
            assertRefusal(() -> validate(details(null, key)), HttpStatus.UNPROCESSABLE_ENTITY, "invalid-photo-key");
        }
    }

    @Test
    @DisplayName("lien valide mais capture d'un autre : refusée quand même (422 invalid-photo-key)")
    void bothGivenAreBothChecked() {
        assertRefusal(() -> validate(details(CART_URL, "bids/" + UUID.randomUUID() + "/cart.jpg")),
                HttpStatus.UNPROCESSABLE_ENTITY, "invalid-photo-key");
        assertRefusal(() -> validate(details("http://zara.com", "bids/" + SENDER + "/cart.jpg")),
                HttpStatus.UNPROCESSABLE_ENTITY, "shopping-invalid-cart-url");
    }

    // ── Écriture de la fiche ─────────────────────────────────────────────────

    private static BidEntity savedBid() {
        BidEntity bid = new BidEntity();
        ReflectionTestUtils.setField(bid, "id", UUID.randomUUID());
        bid.setSenderId(SENDER);
        return bid;
    }

    @Test
    @DisplayName("fiche neuve : lien et capture du panier enregistrés, nettoyés")
    void recordCreationStoresTheCartProof() {
        BidEntity bid = savedBid();
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.empty());

        gate.recordCreation(bid, details("  " + CART_URL + " ", " bids/" + SENDER + "/cart.jpg "));

        ArgumentCaptor<ShoppingParcelEntity> saved = ArgumentCaptor.forClass(ShoppingParcelEntity.class);
        verify(parcels).save(saved.capture());
        assertThat(saved.getValue().getCartUrl()).isEqualTo(CART_URL);
        assertThat(saved.getValue().getCartCaptureKey()).isEqualTo("bids/" + SENDER + "/cart.jpg");
        assertThat(saved.getValue().getCartCapturePurgedAt()).isNull();
    }

    @Test
    @DisplayName("capture déjà jointe à une autre demande vivante : 422 invalid-photo-key, rien d'écrit")
    void captureAlreadyUsedByAnotherLiveRequestIsRefused() {
        BidEntity bid = savedBid();
        String key = "bids/" + SENDER + "/cart.jpg";
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.empty());
        when(parcels.existsLiveCartCaptureOnOtherBid(key, bid.getId())).thenReturn(true);

        assertRefusal(() -> gate.recordCreation(bid, details(null, key)), HttpStatus.UNPROCESSABLE_ENTITY,
                "invalid-photo-key");
        verify(parcels, org.mockito.Mockito.never()).save(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("reprise en colis ordinaire : la capture du panier est détachée avant la suppression de la fiche")
    void resumeAsAStandardParcelDetachesTheCartCapture() {
        BidEntity bid = savedBid();
        ShoppingParcelEntity existing = new ShoppingParcelEntity(bid.getId(), "Zara", LocalDate.now().plusDays(3));
        existing.setCartCaptureKey("bids/" + SENDER + "/cart.jpg");
        existing.setCartUrl(CART_URL);
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.of(existing));

        gate.recordCreation(bid, null);

        assertThat(existing.getCartCaptureKey()).isNull();
        assertThat(existing.getDeletedAt()).isNotNull();
        verify(parcels).save(existing);
    }

    @Test
    @DisplayName("reprise : nouvelle capture du panier, le marqueur de purge de l'ancienne tombe ; même capture, gardé")
    void recordCreationOnResumeFollowsTheNewCapture() {
        BidEntity bid = savedBid();
        ShoppingParcelEntity existing = new ShoppingParcelEntity(bid.getId(), "Zara", LocalDate.now().plusDays(3));
        existing.setCartCaptureKey("bids/" + SENDER + "/old.jpg");
        existing.setCartCapturePurgedAt(LocalDateTime.now());
        when(parcels.findByBidId(bid.getId())).thenReturn(Optional.of(existing));

        gate.recordCreation(bid, details(null, "bids/" + SENDER + "/old.jpg"));
        assertThat(existing.getCartCapturePurgedAt()).as("même capture").isNotNull();

        gate.recordCreation(bid, details(null, "bids/" + SENDER + "/new.jpg"));
        assertThat(existing.getCartCaptureKey()).isEqualTo("bids/" + SENDER + "/new.jpg");
        assertThat(existing.getCartUrl()).isNull();
        assertThat(existing.getCartCapturePurgedAt()).as("nouvelle capture").isNull();

        gate.recordCreation(bid, details(CART_URL, null));
        assertThat(existing.getCartUrl()).isEqualTo(CART_URL);
        assertThat(existing.getCartCaptureKey()).isNull();
    }
}
