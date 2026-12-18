package com.yadony.api.shopping;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stripe.model.PaymentIntent;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidCheckoutService;
import com.yadony.api.matching.BidNegotiationService;
import com.yadony.api.matching.BidService;
import com.yadony.api.payments.StripeGateway;
import com.yadony.api.payments.wallet.WalletAccountEntity;
import com.yadony.api.payments.wallet.WalletAccountRepository;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yadony.api.shopping.ShoppingBidFixtures.checkout;
import static com.yadony.api.shopping.ShoppingBidFixtures.firmOffer;
import static com.yadony.api.shopping.ShoppingBidFixtures.proposal;
import static com.yadony.api.shopping.ShoppingBidFixtures.shopping;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.endsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Shopping ouvert à quelques comptes seulement ({@code yadony.shopping.posthog-gate-enabled}, drapeau PostHog
 * {@code shopping-achat-en-ligne}) : seuls les comptes du drapeau créent un colis achat en ligne (trois chemins) et
 * cherchent des voyageurs pour leur commande ; les autres reçoivent le 404 {@code feature-disabled} de l'interrupteur
 * éteint, et leurs colis ordinaires ne changent pas. Tout ce qui agit sur un achat déjà créé ignore le drapeau : un
 * voyageur hors drapeau donne son accord de réception, accepte le prix, règle la commission et reçoit l'achat d'un
 * testeur ; le testeur retiré du drapeau enregistre encore ses commandes. Le drapeau est bouchonné
 * ({@link ShoppingAccountGate}) : l'appel à PostHog est couvert par {@code PosthogShoppingAccountGateTest}.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
@TestPropertySource(properties = {"yadony.shopping.enabled=true", "yadony.shopping.cash-allowed=true",
        "yadony.shopping.posthog-gate-enabled=true"})
@DisplayName("Shopping réservé aux comptes du drapeau PostHog (Postgres)")
class ShoppingPosthogGateIT {

    private static final BigDecimal VALUE = new BigDecimal("40");

    private static EmbeddedPostgres postgres;

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired BidService bidService;
    @Autowired BidCheckoutService bidCheckoutService;
    @Autowired BidNegotiationService bidNegotiationService;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired WalletAccountRepository walletAccountRepository;
    @Autowired JdbcTemplate jdbc;

    @MockitoBean StripeGateway stripeGateway;
    @MockitoBean FirebaseContactService firebaseContact;
    @MockitoBean StorageService storage;
    @MockitoBean ShoppingAccountGate accountGate;

    private ShoppingBidFixtures fx;
    private ShoppingBidFixtures.Sender tester;
    private ShoppingBidFixtures.Sender other;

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
        tester = fx.sender();
        other = fx.sender();
        // Seul le testeur est dans le drapeau PostHog : ni l'autre expéditeur, ni le voyageur.
        when(accountGate.allows(anyString())).thenReturn(false);
        when(accountGate.allows(tester.uid())).thenReturn(true);
        when(stripeGateway.createPaymentIntent(any())).thenAnswer(inv -> {
            PaymentIntent pi = new PaymentIntent();
            pi.setId("pi_shopping_gate_" + UUID.randomUUID());
            pi.setClientSecret("secret_shopping_gate");
            return pi;
        });
        when(firebaseContact.getContact(anyString()))
                .thenReturn(new FirebaseContactService.Contact("+221770009911", null));
        when(storage.generatePresignedUrl(anyString(), any(Duration.class)))
                .thenAnswer(call -> "https://r2.test/signed/" + call.getArgument(0));
    }

    private static RequestPostProcessor as(String uid, String... roles) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                java.util.Arrays.stream(roles).map(r -> new SimpleGrantedAuthority("ROLE_" + r)).toList()));
    }

    private static void assertFeatureDisabled(Runnable creation) {
        assertThatThrownBy(creation::run).isInstanceOfSatisfying(YadonyBusinessException.class, ex -> {
            assertThat(ex.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
            assertThat(ex.getErrorCode()).isEqualTo("feature-disabled");
        });
    }

    private String bidStatus(UUID bidId) {
        return jdbc.queryForObject("SELECT status FROM bids WHERE id = ?", String.class, bidId);
    }

    // ── Création : réservée aux comptes du drapeau ───────────────────────────

    @Test
    @DisplayName("compte hors drapeau : 404 feature-disabled sur les trois chemins de création, rien d'écrit")
    void accountOutsideTheFlagCannotCreateAShoppingParcel() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);

        assertFeatureDisabled(() -> bidNegotiationService.propose(trip.getId(), other.uid(),
                proposal("STRIPE", shopping(7), VALUE), new MockHttpServletRequest()));
        assertFeatureDisabled(() -> bidService.createBid(trip.getId(), other.uid(),
                firmOffer("STRIPE", shopping(7), VALUE), new MockHttpServletRequest()));
        assertFeatureDisabled(() -> bidCheckoutService.checkout(other.uid(), checkout(trip.getId(), shopping(7), VALUE),
                new MockHttpServletRequest()));
        // Par HTTP : le problem+json de l'interrupteur éteint, à l'identique.
        mockMvc.perform(post("/announcements/{id}/bids/negotiation", trip.getId()).with(as(other.uid(), "SENDER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(proposal("STRIPE", shopping(7), VALUE))))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("feature-disabled"))
                .andExpect(jsonPath("$.type").value(endsWith("/feature-disabled")));

        assertThat(fx.bids(trip.getId())).isZero();
        assertThat(fx.shoppingRowsOnTrip(trip.getId())).isZero();
    }

    @Test
    @DisplayName("compte hors drapeau : ses colis ordinaires se créent comme avant, sans demander le drapeau")
    void accountOutsideTheFlagKeepsOrdinaryParcels() {
        AnnouncementEntity trip = fx.planeTrip(10);

        UUID firm = bidService.createBid(trip.getId(), other.uid(), firmOffer("STRIPE", null, null),
                new MockHttpServletRequest()).id();
        AnnouncementEntity second = fx.planeTrip(11);
        UUID thread = bidNegotiationService.propose(second.getId(), other.uid(), proposal("STRIPE", null, null),
                new MockHttpServletRequest()).bidId();
        AnnouncementEntity third = fx.planeTrip(12);
        UUID paid = bidCheckoutService.checkout(other.uid(), checkout(third.getId(), null, null),
                new MockHttpServletRequest()).bidId();

        for (UUID bidId : new UUID[]{firm, thread, paid}) {
            assertThat(fx.bidRow(bidId).get("parcel_kind")).isEqualTo("STANDARD");
        }
        verify(accountGate, never()).allows(other.uid());
    }

    @Test
    @DisplayName("compte du drapeau : la proposition crée un colis SHOPPING")
    void testerCreatesAShoppingParcel() {
        AnnouncementEntity trip = fx.planeTrip(10);

        UUID bidId = bidNegotiationService.propose(trip.getId(), tester.uid(), proposal("STRIPE", shopping(7), VALUE),
                new MockHttpServletRequest()).bidId();

        assertThat(fx.bidRow(bidId).get("parcel_kind")).isEqualTo("SHOPPING");
        assertThat(fx.shoppingRows(bidId)).hasSize(1);
    }

    @Test
    @DisplayName("voyageurs pour ma commande : 404 feature-disabled hors drapeau, la liste pour un compte du drapeau")
    void shoppingTripsSearchIsReservedToTheFlag() throws Exception {
        mockMvc.perform(get("/announcements/shopping-trips").param("merchantCodes", "zara")
                        .with(as(other.uid(), "SENDER")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("feature-disabled"));

        mockMvc.perform(get("/announcements/shopping-trips").param("merchantCodes", "zara")
                        .with(as(tester.uid(), "SENDER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deliveryDate").exists());
    }

    // ── Achat déjà créé : le drapeau ne compte plus ──────────────────────────

    @Test
    @DisplayName("achat d'un testeur : un voyageur hors drapeau accorde, accepte, règle la commission et le reçoit ; "
            + "le testeur retiré du drapeau commande encore")
    void travelerOutsideTheFlagHandlesATesterParcel() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        UUID bidId = bidNegotiationService.propose(trip.getId(), tester.uid(), proposal("CASH", shopping(7), VALUE),
                new MockHttpServletRequest()).bidId();
        RequestPostProcessor traveler = as(fx.travelerUid(), "TRAVELER");

        // Accord de réception (adresse) du voyageur hors drapeau.
        Map<String, Object> consent = new LinkedHashMap<>();
        consent.put("street", "12 rue des Lilas");
        consent.put("postalCode", "75019");
        consent.put("city", "Paris");
        consent.put("country", "FR");
        consent.put("recipientName", "Awa Diallo");
        consent.put("consent", true);
        mockMvc.perform(put("/bids/{id}/shopping/reception-consent", bidId).with(traveler)
                        .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(consent)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("CONSENTED"));

        // Acceptation du prix dans la discussion, puis règlement de la commission (transport en espèces).
        mockMvc.perform(post("/bids/{id}/negotiation/accept", bidId).with(traveler))
                .andExpect(status().isOk());
        assertThat(bidStatus(bidId)).isEqualTo("PENDING");
        WalletAccountEntity wallet = new WalletAccountEntity();
        wallet.setUserId(fx.travelerId);
        wallet.setCurrency("EUR");
        wallet.setBalance(new BigDecimal("500"));
        walletAccountRepository.saveAndFlush(wallet);
        mockMvc.perform(post("/bids/{id}/accept-with-commission", bidId).with(traveler))
                .andExpect(status().isOk());
        assertThat(bidStatus(bidId)).isEqualTo("ACCEPTED");

        // Le testeur sort du drapeau : son achat accepté continue de vivre.
        when(accountGate.allows(tester.uid())).thenReturn(false);
        mockMvc.perform(post("/bids/{id}/shopping/orders", bidId).with(as(tester.uid(), "SENDER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderNumber\":\"ZA-1\",\"amount\":39.90,\"currency\":\"EUR\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.shopping.orders.length()").value(1));

        // Réception de l'achat par le voyageur hors drapeau : la remise est faite.
        Map<String, Object> reception = new LinkedHashMap<>();
        reception.put("photoKeys", List.of("tracking/" + bidId + "/1700000000_DEPART.jpg"));
        reception.put("weightKg", new BigDecimal("2.5"));
        reception.put("conform", true);
        mockMvc.perform(post("/bids/{id}/shopping/reception", bidId).with(traveler)
                        .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(reception)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("HANDED_OVER"))
                .andExpect(jsonPath("$.shopping.state").value("RECEIVED"));

        // Le drapeau n'a été demandé que pour la création, jamais pour le voyageur.
        verify(accountGate, never()).allows(fx.travelerUid());
    }
}
