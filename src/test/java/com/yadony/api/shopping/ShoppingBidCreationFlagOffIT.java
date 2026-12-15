package com.yadony.api.shopping;

import com.stripe.model.PaymentIntent;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidCheckoutService;
import com.yadony.api.matching.BidNegotiationService;
import com.yadony.api.matching.BidService;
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
import java.util.UUID;

import static com.yadony.api.shopping.ShoppingBidFixtures.checkout;
import static com.yadony.api.shopping.ShoppingBidFixtures.firmOffer;
import static com.yadony.api.shopping.ShoppingBidFixtures.proposal;
import static com.yadony.api.shopping.ShoppingBidFixtures.shopping;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Drapeau {@code yadony.shopping.enabled} éteint : un bloc shopping répond 404 {@code feature-disabled} sur les trois
 * chemins de création et n'écrit rien, formulaire classique fermé compris (jamais 422
 * {@code shopping-classic-path-closed}, qui trahirait la fonction) ; sans bloc, les colis ordinaires se créent comme avant ({@code STANDARD}).
 */
@SpringBootTest
@ActiveProfiles("e2e")
// Formulaire classique fermé aussi (lot 3) : le drapeau éteint répond 404 avant tout 422 shopping-classic-path-closed.
@TestPropertySource(properties = {"yadony.shopping.enabled=false", "yadony.shopping.classic-path-enabled=false"})
@DisplayName("Création d'un colis achat en ligne, drapeau éteint (Postgres)")
class ShoppingBidCreationFlagOffIT {

    private static EmbeddedPostgres postgres;

    @Autowired BidService bidService;
    @Autowired BidCheckoutService bidCheckoutService;
    @Autowired BidNegotiationService bidNegotiationService;
    @Autowired AnnouncementRepository announcementRepository;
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
        when(stripeGateway.createPaymentIntent(any())).thenAnswer(inv -> {
            PaymentIntent pi = new PaymentIntent();
            pi.setId("pi_shopping_off_" + UUID.randomUUID());
            pi.setClientSecret("secret_shopping_off");
            return pi;
        });
    }

    private static void assertFeatureDisabled(Runnable creation) {
        assertThatThrownBy(creation::run).isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
            assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(ex.getErrorCode()).isEqualTo("feature-disabled");
        });
    }

    @Test
    @DisplayName("trajet à prix ferme + bloc shopping, drapeau éteint : proposition 404 feature-disabled (jamais le 422 du prix ferme), rien d'écrit")
    void flagOffOnFixedPriceTripIs404() {
        AnnouncementEntity trip = fx.planeTrip(10);
        trip.setNegotiable(false);
        announcementRepository.saveAndFlush(trip);
        ShoppingBidFixtures.Sender s = fx.sender();

        assertFeatureDisabled(() -> bidNegotiationService.propose(trip.getId(), s.uid(),
                proposal("STRIPE", shopping(3), new BigDecimal("40")), new MockHttpServletRequest()));

        assertThat(fx.bids(trip.getId())).isZero();
        assertThat(fx.shoppingRowsOnTrip(trip.getId())).isZero();
    }

    @Test
    @DisplayName("bloc shopping : 404 feature-disabled sur les trois chemins, même formulaire classique fermé, rien d'écrit")
    void flagOffRejectsShopping() {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender s = fx.sender();
        BigDecimal value = new BigDecimal("40");

        assertFeatureDisabled(() -> bidNegotiationService.propose(trip.getId(), s.uid(),
                proposal("STRIPE", shopping(3), value), new MockHttpServletRequest()));
        assertFeatureDisabled(() -> bidService.createBid(trip.getId(), s.uid(),
                firmOffer("STRIPE", shopping(3), value), new MockHttpServletRequest()));
        assertFeatureDisabled(() -> bidCheckoutService.checkout(s.uid(), checkout(trip.getId(), shopping(3), value),
                new MockHttpServletRequest()));

        assertThat(fx.bids(trip.getId())).isZero();
        assertThat(fx.shoppingRowsOnTrip(trip.getId())).isZero();
    }

    @Test
    @DisplayName("sans bloc shopping : création normale, colis STANDARD")
    void flagOffKeepsStandardParcels() {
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
}
