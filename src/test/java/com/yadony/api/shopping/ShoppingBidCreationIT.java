package com.yadony.api.shopping;

import com.stripe.model.PaymentIntent;
import com.stripe.param.PaymentIntentCreateParams;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidCheckoutService;
import com.yadony.api.matching.BidNegotiationService;
import com.yadony.api.matching.BidService;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.matching.dto.BidCheckoutResponse;
import com.yadony.api.matching.dto.BidNegotiationResponse;
import com.yadony.api.matching.dto.BidResponse;
import com.yadony.api.payments.StripeGateway;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static com.yadony.api.shopping.ShoppingBidFixtures.checkout;
import static com.yadony.api.shopping.ShoppingBidFixtures.firmOffer;
import static com.yadony.api.shopping.ShoppingBidFixtures.proposal;
import static com.yadony.api.shopping.ShoppingBidFixtures.shopping;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Création d'un colis achat en ligne par les trois chemins (offre ferme, proposition de prix, paiement carte), drapeau
 * allumé, sur PostgreSQL embarqué avec toutes les migrations Flyway et {@code ddl-auto=validate} : le colis naît
 * {@code SHOPPING} avec sa fiche {@code AWAITING_CONSENT}, quel que soit le moyen de paiement du transport ; les règles
 * (avion, valeur, délai, preuve du panier) refusent avant toute écriture, la reprise d'un paiement en attente suit la
 * nouvelle demande. Drapeau éteint : voir
 * {@link ShoppingBidCreationFlagOffIT}.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@TestPropertySource(properties = {"yadony.shopping.enabled=true", "yadony.shopping.cash-allowed=true"})
@DisplayName("Création d'un colis achat en ligne, trois chemins (Postgres)")
class ShoppingBidCreationIT {

    private static EmbeddedPostgres postgres;

    @Autowired BidService bidService;
    @Autowired BidCheckoutService bidCheckoutService;
    @Autowired BidNegotiationService bidNegotiationService;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired ShoppingPhotoReferenceSource referenceSource;
    @Autowired JdbcTemplate jdbc;

    @MockitoBean StripeGateway stripeGateway;

    private ShoppingBidFixtures fx;

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        if (postgres != null) postgres.close();
    }

    @DynamicPropertySource
    static void configurePostgres(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl("postgres", "postgres"));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "postgres");
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.enabled", () -> true);
    }

    @BeforeEach
    void setUp() throws Exception {
        fx = new ShoppingBidFixtures(jdbc, announcementRepository);
        // Stripe simulé : une intention créée reste relisible, encore à payer, au même montant (reprise du paiement).
        Map<String, PaymentIntent> created = new ConcurrentHashMap<>();
        when(stripeGateway.createPaymentIntent(any())).thenAnswer(inv -> {
            PaymentIntentCreateParams params = inv.getArgument(0);
            PaymentIntent pi = new PaymentIntent();
            pi.setId("pi_shopping_" + UUID.randomUUID());
            pi.setClientSecret("secret_shopping");
            pi.setStatus("requires_payment_method");
            pi.setAmount(params.getAmount());
            pi.setCurrency(params.getCurrency());
            created.put(pi.getId(), pi);
            return pi;
        });
        when(stripeGateway.retrievePaymentIntent(any()))
                .thenAnswer(inv -> created.get(inv.getArgument(0, String.class)));
    }

    private static final BigDecimal VALUE = new BigDecimal("40");

    private static void assertRefused(Runnable creation, HttpStatus status, String code) {
        assertThatThrownBy(creation::run).isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
            assertThat(ex.getStatus()).isEqualTo(status);
            assertThat(ex.getErrorCode()).isEqualTo(code);
        });
    }

    // ── Les trois chemins créent un colis shopping ───────────────────────────

    @Test
    @DisplayName("négociation avec bloc shopping, carte, sans photo : fil NEGOTIATING, SHOPPING, fiche AWAITING_CONSENT")
    void negotiationWithShoppingBlockCreatesShoppingBid() {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender s = fx.sender();

        BidNegotiationResponse thread = bidNegotiationService.propose(trip.getId(), s.uid(),
                proposal("STRIPE", shopping(7), VALUE), new MockHttpServletRequest());

        Map<String, Object> bid = fx.bidRow(thread.bidId());
        assertThat(bid.get("status")).isEqualTo("NEGOTIATING");
        assertThat(bid.get("parcel_kind")).isEqualTo("SHOPPING");
        assertThat(fx.shoppingRows(thread.bidId())).singleElement().satisfies(row -> {
            assertThat(row.get("state")).isEqualTo("AWAITING_CONSENT");
            assertThat(row.get("merchant_name")).isEqualTo("Zara");
            assertThat(row.get("merchant_code")).isEqualTo("zara");
            assertThat(row.get("expected_delivery_date")).hasToString(LocalDate.now(ZoneOffset.UTC).plusDays(7).toString());
        });
    }

    @Test
    @DisplayName("offre ferme avec bloc shopping et carte : colis SHOPPING et fiche AWAITING_CONSENT")
    void firmOfferWithShoppingBlockCreatesShoppingBid() {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender s = fx.sender();

        BidResponse created = bidService.createBid(trip.getId(), s.uid(),
                firmOffer("STRIPE", shopping(7), VALUE), new MockHttpServletRequest());

        assertThat(fx.bidRow(created.id()).get("parcel_kind")).isEqualTo("SHOPPING");
        assertThat(fx.shoppingRows(created.id())).singleElement()
                .satisfies(row -> assertThat(row.get("state")).isEqualTo("AWAITING_CONSENT"));
    }

    @Test
    @DisplayName("paiement carte avec bloc shopping : colis AWAITING_PAYMENT SHOPPING et fiche AWAITING_CONSENT")
    void checkoutWithShoppingBlockCreatesShoppingBid() {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender s = fx.sender();

        BidCheckoutResponse created = bidCheckoutService.checkout(s.uid(),
                checkout(trip.getId(), shopping(7), VALUE), new MockHttpServletRequest());

        Map<String, Object> bid = fx.bidRow(created.bidId());
        assertThat(bid.get("status")).isEqualTo("AWAITING_PAYMENT");
        assertThat(bid.get("parcel_kind")).isEqualTo("SHOPPING");
        assertThat(fx.shoppingRows(created.bidId())).singleElement().satisfies(row -> {
            assertThat(row.get("state")).isEqualTo("AWAITING_CONSENT");
            assertThat(row.get("merchant_name")).isEqualTo("Zara");
        });
    }

    @Test
    @DisplayName("sans bloc shopping : colis STANDARD et aucune fiche, sur les trois chemins")
    void withoutShoppingBlockTheParcelStaysStandard() {
        AnnouncementEntity trip = fx.planeTrip(10);

        UUID firm = bidService.createBid(trip.getId(), fx.sender().uid(), firmOffer("STRIPE", null, null),
                new MockHttpServletRequest()).id();
        UUID thread = bidNegotiationService.propose(trip.getId(), fx.sender().uid(),
                proposal("STRIPE", null, null), new MockHttpServletRequest()).bidId();
        UUID paid = bidCheckoutService.checkout(fx.sender().uid(), checkout(trip.getId(), null, null),
                new MockHttpServletRequest()).bidId();

        for (UUID bidId : new UUID[]{firm, thread, paid}) {
            assertThat(fx.bidRow(bidId).get("parcel_kind")).isEqualTo("STANDARD");
            assertThat(fx.shoppingRows(bidId)).isEmpty();
        }
    }

    // ── Refus avant toute écriture ───────────────────────────────────────────

    @Test
    @DisplayName("espèces, offre ferme : toujours 422 shopping-cash-not-allowed, rien d'écrit (le prix passe par la discussion)")
    void cashFirmOfferIsRefusedForAShoppingParcel() {
        AnnouncementEntity trip = fx.planeTrip(10);

        assertRefused(() -> bidService.createBid(trip.getId(), fx.sender().uid(),
                firmOffer("CASH", shopping(7), VALUE), new MockHttpServletRequest()),
                HttpStatus.UNPROCESSABLE_ENTITY, "shopping-cash-not-allowed");

        assertThat(fx.bids(trip.getId())).isZero();
        assertThat(fx.shoppingRowsOnTrip(trip.getId())).isZero();
    }

    @Test
    @DisplayName("espèces à la livraison, proposition (lot 4) : fil NEGOTIATING en espèces, SHOPPING, fiche AWAITING_CONSENT")
    void cashProposalIsAcceptedForAShoppingParcel() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);

        BidNegotiationResponse thread = bidNegotiationService.propose(trip.getId(), fx.sender().uid(),
                proposal("CASH", shopping(7), VALUE), new MockHttpServletRequest());

        Map<String, Object> bid = fx.bidRow(thread.bidId());
        assertThat(bid.get("status")).isEqualTo("NEGOTIATING");
        assertThat(bid.get("parcel_kind")).isEqualTo("SHOPPING");
        assertThat(thread.paymentMethod()).isEqualTo("CASH");
        assertThat(fx.shoppingRows(thread.bidId())).singleElement()
                .satisfies(row -> assertThat(row.get("state")).isEqualTo("AWAITING_CONSENT"));
        verify(stripeGateway, never()).createPaymentIntent(any());
    }

    // ── Preuve du panier ─────────────────────────────────────────────────────

    @Test
    @DisplayName("sans lien ni capture du panier : 422 shopping-cart-proof-required sur les trois chemins, rien d'écrit ni payé")
    void cartProofIsRequiredOnTheThreePaths() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender s = fx.sender();
        var noProof = shopping(7, null, " ");

        assertRefused(() -> bidNegotiationService.propose(trip.getId(), s.uid(),
                proposal("STRIPE", noProof, VALUE), new MockHttpServletRequest()),
                HttpStatus.UNPROCESSABLE_ENTITY, "shopping-cart-proof-required");
        assertRefused(() -> bidService.createBid(trip.getId(), s.uid(),
                firmOffer("STRIPE", noProof, VALUE), new MockHttpServletRequest()),
                HttpStatus.UNPROCESSABLE_ENTITY, "shopping-cart-proof-required");
        assertRefused(() -> bidCheckoutService.checkout(s.uid(), checkout(trip.getId(), noProof, VALUE),
                new MockHttpServletRequest()), HttpStatus.UNPROCESSABLE_ENTITY, "shopping-cart-proof-required");

        assertThat(fx.bids(trip.getId())).isZero();
        assertThat(fx.shoppingRowsOnTrip(trip.getId())).isZero();
        verify(stripeGateway, never()).createPaymentIntent(any());
    }

    @Test
    @DisplayName("lien du panier non HTTPS : 422 shopping-invalid-cart-url ; capture d'un autre : 422 invalid-photo-key")
    void invalidCartProofIsRefused() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender s = fx.sender();
        ShoppingBidFixtures.Sender other = fx.sender();

        assertRefused(() -> bidNegotiationService.propose(trip.getId(), s.uid(),
                proposal("STRIPE", shopping(7, "http://www.zara.com/cart", null), VALUE),
                new MockHttpServletRequest()), HttpStatus.UNPROCESSABLE_ENTITY, "shopping-invalid-cart-url");
        assertRefused(() -> bidCheckoutService.checkout(s.uid(), checkout(trip.getId(),
                shopping(7, null, "bids/" + other.id() + "/cart.jpg"), VALUE), new MockHttpServletRequest()),
                HttpStatus.UNPROCESSABLE_ENTITY, "invalid-photo-key");

        assertThat(fx.bids(trip.getId())).isZero();
        verify(stripeGateway, never()).createPaymentIntent(any());
    }

    @Test
    @DisplayName("capture du panier de l'expéditeur seule : enregistrée sur la fiche, sans lien")
    void ownCartCaptureIsStored() {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender s = fx.sender();
        String key = "bids/" + s.id() + "/1700000000_cart.jpg";

        UUID bidId = bidNegotiationService.propose(trip.getId(), s.uid(),
                proposal("STRIPE", shopping(7, null, key), VALUE), new MockHttpServletRequest()).bidId();

        assertThat(fx.shoppingRows(bidId)).singleElement().satisfies(row -> {
            assertThat(row.get("cart_capture_key")).isEqualTo(key);
            assertThat(row.get("cart_url")).isNull();
        });
    }

    @Test
    @DisplayName("trajet à J+9 : livraison J+8 refusée (shopping-delivery-too-late), J+7 (fin du délai Zara) acceptée")
    void deliveryTooCloseToDepartureIsRejected() {
        AnnouncementEntity trip = fx.planeTrip(9);
        ShoppingBidFixtures.Sender s = fx.sender();

        assertRefused(() -> bidNegotiationService.propose(trip.getId(), s.uid(),
                proposal("STRIPE", shopping(8), VALUE), new MockHttpServletRequest()),
                HttpStatus.UNPROCESSABLE_ENTITY, "shopping-delivery-too-late");
        assertRefused(() -> bidCheckoutService.checkout(s.uid(), checkout(trip.getId(), shopping(8), VALUE),
                new MockHttpServletRequest()), HttpStatus.UNPROCESSABLE_ENTITY, "shopping-delivery-too-late");
        assertThat(fx.bids(trip.getId())).isZero();

        BidNegotiationResponse accepted = bidNegotiationService.propose(trip.getId(), s.uid(),
                proposal("STRIPE", shopping(7), VALUE), new MockHttpServletRequest());
        assertThat(fx.bidRow(accepted.bidId()).get("parcel_kind")).isEqualTo("SHOPPING");
    }

    @Test
    @DisplayName("date de livraison passée : 422 shopping-delivery-in-past")
    void deliveryInThePastIsRejected() {
        AnnouncementEntity trip = fx.planeTrip(10);

        assertRefused(() -> bidNegotiationService.propose(trip.getId(), fx.sender().uid(),
                proposal("STRIPE", shopping(-1), VALUE), new MockHttpServletRequest()),
                HttpStatus.UNPROCESSABLE_ENTITY, "shopping-delivery-in-past");
        assertThat(fx.bids(trip.getId())).isZero();
    }

    @Test
    @DisplayName("sans valeur du colis : 422 shopping-value-required (trois chemins), aucun colis")
    void missingParcelValueIsRejected() {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender s = fx.sender();

        assertRefused(() -> bidNegotiationService.propose(trip.getId(), s.uid(),
                proposal("STRIPE", shopping(7), null), new MockHttpServletRequest()),
                HttpStatus.UNPROCESSABLE_ENTITY, "shopping-value-required");
        assertRefused(() -> bidService.createBid(trip.getId(), s.uid(),
                firmOffer("STRIPE", shopping(7), null), new MockHttpServletRequest()),
                HttpStatus.UNPROCESSABLE_ENTITY, "shopping-value-required");
        assertRefused(() -> bidCheckoutService.checkout(s.uid(), checkout(trip.getId(), shopping(7), null),
                new MockHttpServletRequest()), HttpStatus.UNPROCESSABLE_ENTITY, "shopping-value-required");

        assertThat(fx.bids(trip.getId())).isZero();
    }

    @Test
    @DisplayName("trajet en voiture : 422 shopping-air-only (trois chemins), aucun colis")
    void nonAirTripIsRejected() {
        AnnouncementEntity trip = fx.trip(TransportMode.CAR, 10);
        ShoppingBidFixtures.Sender s = fx.sender();

        assertRefused(() -> bidNegotiationService.propose(trip.getId(), s.uid(),
                proposal("STRIPE", shopping(7), VALUE), new MockHttpServletRequest()),
                HttpStatus.UNPROCESSABLE_ENTITY, "shopping-air-only");
        assertRefused(() -> bidService.createBid(trip.getId(), s.uid(),
                firmOffer("STRIPE", shopping(7), VALUE), new MockHttpServletRequest()),
                HttpStatus.UNPROCESSABLE_ENTITY, "shopping-air-only");
        assertRefused(() -> bidCheckoutService.checkout(s.uid(), checkout(trip.getId(), shopping(7), VALUE),
                new MockHttpServletRequest()), HttpStatus.UNPROCESSABLE_ENTITY, "shopping-air-only");

        assertThat(fx.bids(trip.getId())).isZero();
    }

    @Test
    @DisplayName("un refus de règle n'écrit rien : aucune fiche, même sur le paiement carte")
    void aRefusalLeavesNoShoppingRow() {
        AnnouncementEntity trip = fx.planeTrip(9);

        assertRefused(() -> bidCheckoutService.checkout(fx.sender().uid(),
                checkout(trip.getId(), shopping(8), VALUE), new MockHttpServletRequest()),
                HttpStatus.UNPROCESSABLE_ENTITY, "shopping-delivery-too-late");

        assertThat(fx.shoppingRowsOnTrip(trip.getId())).isZero();
    }

    // ── Reprise d'un paiement en attente (checkout) ──────────────────────────

    @Test
    @DisplayName("reprise : ordinaire puis shopping, même colis passé SHOPPING avec sa fiche")
    void resumeStandardThenShoppingTurnsTheBidIntoShopping() {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender s = fx.sender();

        UUID first = bidCheckoutService.checkout(s.uid(), checkout(trip.getId(), null, null),
                new MockHttpServletRequest()).bidId();
        assertThat(fx.bidRow(first).get("parcel_kind")).isEqualTo("STANDARD");

        UUID resumed = bidCheckoutService.checkout(s.uid(), checkout(trip.getId(), shopping(7), VALUE),
                new MockHttpServletRequest()).bidId();

        assertThat(resumed).isEqualTo(first);
        assertThat(fx.bidRow(resumed).get("parcel_kind")).isEqualTo("SHOPPING");
        assertThat(fx.shoppingRows(resumed)).singleElement()
                .satisfies(row -> assertThat(row.get("state")).isEqualTo("AWAITING_CONSENT"));
    }

    @Test
    @DisplayName("reprise : shopping puis shopping modifié, une seule fiche mise à jour")
    void resumeShoppingThenShoppingUpdatesTheSingleRow() {
        AnnouncementEntity trip = fx.planeTrip(30); // « Autre site » : date figée à J+25 (lot 3)
        ShoppingBidFixtures.Sender s = fx.sender();

        UUID first = bidCheckoutService.checkout(s.uid(), checkout(trip.getId(), shopping(7), VALUE),
                new MockHttpServletRequest()).bidId();
        UUID resumed = bidCheckoutService.checkout(s.uid(), checkout(trip.getId(),
                new com.yadony.api.matching.dto.ShoppingDetailsRequest(null, "Nike",
                        LocalDate.now(ZoneOffset.UTC).plusDays(25), "https://www.nike.com/fr/cart", null,
                        java.util.List.of(ShoppingBidFixtures.item("Air Max"))),
                VALUE), new MockHttpServletRequest()).bidId();

        assertThat(resumed).isEqualTo(first);
        assertThat(fx.shoppingRows(resumed)).singleElement().satisfies(row -> {
            assertThat(row.get("merchant_name")).isEqualTo("Nike");
            assertThat(row.get("merchant_code")).isNull();
            assertThat(row.get("cart_url")).isEqualTo("https://www.nike.com/fr/cart");
            assertThat(row.get("expected_delivery_date")).hasToString(LocalDate.now(ZoneOffset.UTC).plusDays(25).toString());
        });
        // Articles de la sélection remplacés : l'ancien supprimé en douceur, le nouveau seul vivant, en position 0.
        assertThat(jdbc.queryForList("SELECT name FROM shopping_parcel_items WHERE bid_id = ? AND deleted_at IS NULL",
                String.class, resumed)).containsExactly("Air Max");
        assertThat(jdbc.queryForList("SELECT name FROM shopping_parcel_items WHERE bid_id = ? "
                + "AND deleted_at IS NOT NULL", String.class, resumed)).containsExactly("Robe midi satinée");
    }

    @Test
    @DisplayName("reprise : shopping puis ordinaire puis shopping, le colis redevient STANDARD sans fiche, puis SHOPPING")
    void resumeShoppingThenStandardThenShoppingFollowsEachRequest() {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender s = fx.sender();

        UUID first = bidCheckoutService.checkout(s.uid(), checkout(trip.getId(), shopping(7), VALUE),
                new MockHttpServletRequest()).bidId();
        UUID standard = bidCheckoutService.checkout(s.uid(), checkout(trip.getId(), null, null),
                new MockHttpServletRequest()).bidId();

        assertThat(standard).isEqualTo(first);
        assertThat(fx.bidRow(standard).get("parcel_kind")).isEqualTo("STANDARD");
        assertThat(fx.shoppingRows(standard)).isEmpty();

        UUID again = bidCheckoutService.checkout(s.uid(), checkout(trip.getId(), shopping(8), VALUE),
                new MockHttpServletRequest()).bidId();

        assertThat(again).isEqualTo(first);
        assertThat(fx.bidRow(again).get("parcel_kind")).isEqualTo("SHOPPING");
        assertThat(fx.shoppingRows(again)).singleElement()
                .satisfies(row -> assertThat(row.get("expected_delivery_date"))
                        .hasToString(LocalDate.now(ZoneOffset.UTC).plusDays(8).toString()));
    }

    @Test
    @DisplayName("reprise refusée par une règle (valeur absente) : le colis en attente reste intact")
    void resumeRefusedByARuleLeavesTheBidUntouched() {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender s = fx.sender();
        UUID first = bidCheckoutService.checkout(s.uid(), checkout(trip.getId(), null, null),
                new MockHttpServletRequest()).bidId();

        assertRefused(() -> bidCheckoutService.checkout(s.uid(), checkout(trip.getId(), shopping(7), null),
                new MockHttpServletRequest()), HttpStatus.UNPROCESSABLE_ENTITY, "shopping-value-required");

        assertThat(fx.bidRow(first).get("parcel_kind")).isEqualTo("STANDARD");
        assertThat(fx.shoppingRows(first)).isEmpty();
    }

    // ── Capture du panier : une seule demande vivante, rien d'orphelin ───────

    @Test
    @DisplayName("reprise d'un achat en ligne en colis ordinaire : la capture est détachée de la fiche supprimée, plus revendiquée")
    void resumeAsStandardDetachesTheCartCapture() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender s = fx.sender();
        String key = "bids/" + s.id() + "/cart_" + UUID.randomUUID() + ".jpg";
        UUID first = bidCheckoutService.checkout(s.uid(), checkout(trip.getId(), shopping(7, null, key), VALUE),
                new MockHttpServletRequest()).bidId();
        assertThat(referenceSource.referencedKeys("bids/")).contains(key);

        UUID standard = bidCheckoutService.checkout(s.uid(), checkout(trip.getId(), null, null),
                new MockHttpServletRequest()).bidId();

        assertThat(standard).isEqualTo(first);
        assertThat(jdbc.queryForList("SELECT cart_capture_key FROM shopping_parcels WHERE bid_id = ? "
                + "AND deleted_at IS NOT NULL", String.class, first)).containsExactly((String) null);
        assertThat(referenceSource.referencedKeys("bids/")).doesNotContain(key);
    }

    @Test
    @DisplayName("même capture sur une seconde demande vivante : 422 invalid-photo-key ; après un paiement abandonné : permise")
    void aCartCaptureServesASingleLiveRequest() throws Exception {
        ShoppingBidFixtures.Sender s = fx.sender();
        String key = "bids/" + s.id() + "/cart_" + UUID.randomUUID() + ".jpg";
        AnnouncementEntity first = fx.planeTrip(10);
        UUID closed = bidNegotiationService.propose(first.getId(), s.uid(),
                proposal("STRIPE", shopping(7, null, key), VALUE), new MockHttpServletRequest()).bidId();
        bidNegotiationService.reject(closed, fx.travelerUid());

        AnnouncementEntity second = fx.planeTrip(11);
        assertRefused(() -> bidNegotiationService.propose(second.getId(), s.uid(),
                proposal("STRIPE", shopping(7, null, key), VALUE), new MockHttpServletRequest()),
                HttpStatus.UNPROCESSABLE_ENTITY, "invalid-photo-key");
        assertThat(fx.bids(second.getId())).isZero();
        assertThat(fx.shoppingRowsOnTrip(second.getId())).isZero();

        // L'offre précédente supprimée en douceur (paiement abandonné) ne retient plus la capture.
        jdbc.update("UPDATE bids SET deleted_at = now() WHERE id = ?", closed);
        UUID retry = bidNegotiationService.propose(second.getId(), s.uid(),
                proposal("STRIPE", shopping(7, null, key), VALUE), new MockHttpServletRequest()).bidId();
        assertThat(fx.shoppingRows(retry)).singleElement()
                .satisfies(row -> assertThat(row.get("cart_capture_key")).isEqualTo(key));
    }
}
