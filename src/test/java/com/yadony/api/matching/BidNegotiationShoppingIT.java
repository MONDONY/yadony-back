package com.yadony.api.matching;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stripe.model.PaymentIntent;
import com.stripe.param.PaymentIntentCreateParams;
import com.yadony.api.auth.MobileMoneyPayoutStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.city.GeoNamesDataLoader;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.dto.BidNegotiationCounterRequest;
import com.yadony.api.matching.dto.BidNegotiationResponse;
import com.yadony.api.matching.dto.BidNegotiationStartRequest;
import com.yadony.api.matching.dto.ShoppingDetailsRequest;
import com.yadony.api.matching.dto.ShoppingItemRequest;
import com.yadony.api.payments.EscrowCaptureService;
import com.yadony.api.payments.StripeGateway;
import com.yadony.api.payments.cash.PaymentMethod;
import com.yadony.api.payments.wallet.WalletAccountEntity;
import com.yadony.api.payments.wallet.WalletAccountRepository;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.endsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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
 * Lot 3, discussion d'une commande en ligne (PostgreSQL embarqué, HTTP et services réels) : la proposition s'ouvre sur
 * tout trajet en avion, même à prix ferme, sans aucun paiement avant l'accord ; fin du délai (lot 4) et acheteur
 * contrôlés ; tours illimités mais 20 messages par heure et par auteur ; après l'accord, carte et Mobile Money suivent
 * les chemins habituels. Lot 4 : espèces à la livraison, accord en {@code PENDING} jusqu'au règlement de la commission
 * par le voyageur (chemin existant), adresse cachée jusque-là, refus si le trajet n'accepte plus les espèces. Les colis
 * ordinaires gardent leurs règles (trajet négociable, plafond de tours).
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
@DisplayName("Discussion d'une commande en ligne : tout trajet avion, tours illimités, paiement après l'accord (Postgres)")
class BidNegotiationShoppingIT {

    private static final BigDecimal VALUE = new BigDecimal("40");
    private static final String ROBE_URL = "https://www.zara.com/fr/fr/robe-midi-p02731.html";

    private static EmbeddedPostgres postgres;

    @BeforeAll
    static void startPostgres() throws Exception {
        postgres = EmbeddedPostgres.builder().start();
    }

    @AfterAll
    static void stopPostgres() throws Exception {
        if (postgres != null) {
            postgres.close();
        }
    }

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl("postgres", "postgres"));
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> "postgres");
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.enabled", () -> true);
        registry.add("yadony.shopping.enabled", () -> true);
        // Espèces à la livraison ouvertes (fermées par défaut, lot 4).
        registry.add("yadony.shopping.cash-allowed", () -> true);
        // Rail Mobile Money ouvert (accord payé en Mobile Money), sans tâche planifiée.
        registry.add("yadony.pawapay.enabled", () -> true);
        registry.add("yadony.pawapay.poll-cron", () -> "-");
        registry.add("yadony.pawapay.balance-cron", () -> "-");
        registry.add("yadony.pawapay.deadline-cron", () -> "-");
        // Plafond de tours des colis ordinaires : celui de la production.
        registry.add("yadony.matching.negotiation.max-rounds", () -> 5);
    }

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidNegotiationService negotiationService;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserRepository userRepository;
    @Autowired WalletAccountRepository walletAccountRepository;

    @MockitoBean StripeGateway stripeGateway;
    /**
     * L'acceptation automatique d'un achat en ligne payé déclenche la capture ({@code BidAcceptedEventListener}), qui
     * lit le PaymentIntent par l'API statique de Stripe, hors {@link StripeGateway} : bouchonnée, aucun appel réel ne
     * part vers Stripe pendant la suite.
     */
    @MockitoBean EscrowCaptureService escrowCapture;
    @MockitoBean StorageService storage;
    @MockitoBean GeoNamesDataLoader geoNamesDataLoader;
    @MockitoSpyBean ShoppingGate shoppingGate;

    private UUID travelerId;

    @BeforeEach
    void setUp() throws Exception {
        travelerId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO users (id, firebase_uid, username, status, kyc_status, gp_pro, is_pro_account,
                                   stripe_account_id, stripe_account_status)
                VALUES (?, ?, ?, 'ACTIVE', 'VERIFIED', true, false, ?, 'ONBOARDING_COMPLETE')
                """, travelerId, travelerUid(), ("t" + travelerId.toString().replace("-", "")).substring(0, 20),
                "acct_" + travelerId.toString().replace("-", "").substring(0, 16));
        jdbc.update("INSERT INTO user_roles (user_id, role) VALUES (?, 'TRAVELER')", travelerId);

        Map<String, PaymentIntent> created = new ConcurrentHashMap<>();
        when(stripeGateway.createPaymentIntent(any())).thenAnswer(inv -> {
            PaymentIntentCreateParams params = inv.getArgument(0);
            PaymentIntent pi = new PaymentIntent();
            pi.setId("pi_nego_shopping_" + UUID.randomUUID());
            pi.setClientSecret("secret_nego_shopping");
            pi.setStatus("requires_payment_method");
            pi.setAmount(params.getAmount());
            pi.setCurrency(params.getCurrency());
            created.put(pi.getId(), pi);
            return pi;
        });
        when(stripeGateway.retrievePaymentIntent(any()))
                .thenAnswer(inv -> created.get(inv.getArgument(0, String.class)));
        when(storage.generatePresignedUrl(anyString(), any(Duration.class)))
                .thenAnswer(call -> "https://r2.test/signed/" + call.getArgument(0));
        when(escrowCapture.ensureCaptured(any(), any()))
                .thenReturn(new EscrowCaptureService.Outcome("ch_nego_shopping", true));
    }

    // ── Décor ────────────────────────────────────────────────────────────────

    private String travelerUid() {
        return "uid-nego-shopping-traveler-" + travelerId;
    }

    private record Sender(UUID id, String uid) {}

    private Sender sender() {
        UUID id = UUID.randomUUID();
        String uid = "uid-nego-shopping-sender-" + id;
        jdbc.update("""
                INSERT INTO users (id, firebase_uid, username, status, kyc_status, stripe_customer_id)
                VALUES (?, ?, ?, 'ACTIVE', 'VERIFIED', 'cus_nego_shopping')
                """, id, uid, ("s" + id.toString().replace("-", "")).substring(0, 20));
        jdbc.update("INSERT INTO user_roles (user_id, role) VALUES (?, 'SENDER')", id);
        return new Sender(id, uid);
    }

    /** Trajet en avion Paris → Dakar dans 30 jours, au kilo (8 / kg), négociable ou à prix ferme. */
    private AnnouncementEntity trip(boolean negotiable) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(travelerId);
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureDate(LocalDate.now(ZoneOffset.UTC).plusDays(30));
        a.setArrivalDate(LocalDate.now(ZoneOffset.UTC).plusDays(31));
        a.setTransportMode(TransportMode.PLANE);
        a.setPickupAddressLabel("Aéroport CDG");
        a.setPickupLat(new BigDecimal("49.009000"));
        a.setPickupLng(new BigDecimal("2.547000"));
        a.setDeliveryAddressLabel("Aéroport AIBD");
        a.setDeliveryLat(new BigDecimal("14.739000"));
        a.setDeliveryLng(new BigDecimal("-17.490000"));
        a.setCapacityUnit(CapacityUnit.KG_EXACT);
        a.setAvailableKg(new BigDecimal("20.00"));
        a.setTotalKg(new BigDecimal("20.00"));
        a.setPricePerKg(new BigDecimal("8.00"));
        a.setCurrency("EUR");
        a.setTimezone("Europe/Paris");
        a.setStatus(AnnouncementStatus.ACTIVE);
        a.setNegotiable(negotiable);
        a.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.STRIPE, PaymentMethod.CASH));
        return announcementRepository.saveAndFlush(a);
    }

    private static ShoppingItemRequest item(String merchantCode) {
        return new ShoppingItemRequest("Robe midi satinée", new BigDecimal("39.95"), "EUR", ROBE_URL, null,
                merchantCode);
    }

    private static ShoppingDetailsRequest shopping(String merchantCode, int deliveryInDays, String purchaser) {
        return new ShoppingDetailsRequest(merchantCode, "Boutique", LocalDate.now(ZoneOffset.UTC)
                .plusDays(deliveryInDays), null, null, List.of(item(merchantCode), item(merchantCode)), purchaser);
    }

    private static ShoppingDetailsRequest zara() {
        return shopping("zara", 7, null);
    }

    private static BidNegotiationStartRequest proposal(String paymentMethod, ShoppingDetailsRequest shopping,
                                                      BigDecimal total) {
        return new BidNegotiationStartRequest(new BigDecimal("5"), "Vêtements", "OTHER", "Awa", "+221771234567",
                true, paymentMethod, null, null, null, total, null, null, null, null, null, null,
                null, shopping, shopping != null ? VALUE : null, null);
    }

    private static BidNegotiationStartRequest withWords(String words) {
        return new BidNegotiationStartRequest(new BigDecimal("5"), "Vêtements", "OTHER", "Awa", "+221771234567",
                true, "STRIPE", null, null, null, new BigDecimal("45.00"), null, null, null, null, null, null,
                null, zara(), words, VALUE, null);
    }

    /** Refonte R3 : le mot du client ouvre la discussion, avec sa première proposition ; les deux parties le lisent. */
    @Test
    void openingWordsTravelWithTheFirstProposal() throws Exception {
        Sender sender = sender();
        AnnouncementEntity trip = trip(false);
        String body = propose(sender.uid(), trip.getId(), withWords("  Bonjour, tout tient dans un sac.  "))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.messages[0].body").value("Bonjour, tout tient dans un sac."))
                .andReturn().getResponse().getContentAsString();
        String bidId = objectMapper.readTree(body).get("bidId").asText();
        mockMvc.perform(get("/bids/{id}/negotiation", bidId).with(as(travelerUid())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.messages[0].kind").value("PROPOSAL"))
                .andExpect(jsonPath("$.messages[0].body").value("Bonjour, tout tient dans un sac."));

        propose(sender().uid(), trip.getId(), withWords("   "))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.messages[0].body").doesNotExist());
        propose(sender().uid(), trip.getId(), withWords("a".repeat(281)))
                .andExpect(status().is4xxClientError());
    }

    /**
     * Messagerie coupée par un admin : les textes d'une négociation sont une façon d'écrire, ils sont refusés comme
     * partout ailleurs. Le prix seul reste permis, la sanction porte sur les messages.
     */
    @Test
    void mutedAccountCannotWriteThroughTheNegotiation() throws Exception {
        AnnouncementEntity trip = trip(false);
        Sender muted = sender();
        mute(muted.uid());
        propose(muted.uid(), trip.getId(), withWords("Écrivez-moi ailleurs."))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.type", endsWith("messaging-muted")));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM bids WHERE announcement_id = ?", Long.class,
                trip.getId())).isZero();
        UUID bidId = bidId(propose(muted.uid(), trip.getId(), withWords(null)).andExpect(status().isCreated()));

        consent(bidId);
        mute(travelerUid());
        assertRefused(() -> negotiationService.counter(bidId, travelerUid(),
                new BidNegotiationCounterRequest(new BigDecimal("60"), "Écrivez-moi ailleurs.")),
                HttpStatus.FORBIDDEN, "messaging-muted");
        assertThat(negotiationService.counter(bidId, travelerUid(),
                new BidNegotiationCounterRequest(new BigDecimal("60"), null)).status()).isEqualTo("NEGOTIATING");
    }

    private void mute(String uid) {
        assertThat(jdbc.update("UPDATE users SET messaging_muted_until = ? WHERE firebase_uid = ?",
                java.sql.Timestamp.from(java.time.Instant.now().plusSeconds(3600)), uid)).isEqualTo(1);
    }

    private static RequestPostProcessor as(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    private ResultActions propose(String senderUid, UUID tripId, BidNegotiationStartRequest body) throws Exception {
        return mockMvc.perform(post("/announcements/{id}/bids/negotiation", tripId).with(as(senderUid))
                .header("Accept-Language", "fr")
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)));
    }

    private UUID proposeShopping(Sender sender, AnnouncementEntity trip, String paymentMethod) {
        return negotiationService.propose(trip.getId(), sender.uid(),
                proposal(paymentMethod, zara(), new BigDecimal("50")), new MockHttpServletRequest()).bidId();
    }

    private void consent(UUID bidId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("label", "Chez moi");
        body.put("street", "12 rue des Lilas");
        body.put("postalCode", "75019");
        body.put("city", "Paris");
        body.put("country", "FR");
        body.put("recipientName", "Awa Diallo");
        body.put("consent", true);
        mockMvc.perform(put("/bids/{id}/shopping/reception-consent", bidId).with(as(travelerUid()))
                        .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isOk());
    }

    private BidNegotiationResponse counter(String uid, UUID bidId, String amount) {
        return negotiationService.counter(bidId, uid, new BidNegotiationCounterRequest(new BigDecimal(amount), null));
    }

    private String bidStatus(UUID bidId) {
        return jdbc.queryForObject("SELECT status FROM bids WHERE id = ?", String.class, bidId);
    }

    private long payments(UUID bidId) {
        return jdbc.queryForObject("SELECT count(*) FROM payments WHERE bid_id = ?", Long.class, bidId);
    }

    private long bidsOn(UUID tripId) {
        return jdbc.queryForObject("SELECT count(*) FROM bids WHERE announcement_id = ?", Long.class, tripId);
    }

    /** Portefeuille EUR du voyageur, qui règle la commission d'un accord en espèces. */
    private void fundTravelerWallet(String balance) {
        WalletAccountEntity wallet = new WalletAccountEntity();
        wallet.setUserId(travelerId);
        wallet.setCurrency("EUR");
        wallet.setBalance(new BigDecimal(balance));
        walletAccountRepository.saveAndFlush(wallet);
    }

    private BigDecimal walletBalance() {
        return jdbc.queryForObject("SELECT balance FROM wallet_accounts WHERE user_id = ? AND currency = 'EUR'",
                BigDecimal.class, travelerId);
    }

    private JsonNode readBid(String uid, UUID bidId) throws Exception {
        return objectMapper.readTree(mockMvc.perform(get("/bids/{id}", bidId).with(as(uid)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    private static void assertRefused(ThrowingCallable call, HttpStatus status, String code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
            assertThat(e.getStatus()).isEqualTo(status);
            assertThat(e.getErrorCode()).isEqualTo(code);
        });
    }

    private static UUID bidId(ResultActions result) throws Exception {
        JsonNode json = new ObjectMapper().readTree(result.andReturn().getResponse().getContentAsString());
        return UUID.fromString(json.get("bidId").asText());
    }

    // ── Ouverture ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("trajet à prix ferme, carte : 201, fil NEGOTIATING, aucun PaymentIntent ni paiement")
    void shoppingProposalOnFixedPriceTripCreatesNegotiatingBidWithoutPayment() throws Exception {
        AnnouncementEntity trip = trip(false);

        UUID bidId = bidId(propose(sender().uid(), trip.getId(), proposal("STRIPE", zara(), new BigDecimal("50")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("NEGOTIATING"))
                .andExpect(jsonPath("$.parcelKind").value("SHOPPING"))
                .andExpect(jsonPath("$.roundsLimited").value(false)));

        assertThat(bidStatus(bidId)).isEqualTo("NEGOTIATING");
        assertThat(payments(bidId)).isZero();
        verify(stripeGateway, never()).createPaymentIntent(any());
    }

    @Test
    @DisplayName("colis ordinaire sur un trajet à prix ferme : 422 announcement-not-negotiable, inchangé")
    void ordinaryProposalOnFixedTripStillRefused() throws Exception {
        AnnouncementEntity trip = trip(false);

        propose(sender().uid(), trip.getId(), proposal("STRIPE", null, new BigDecimal("50")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("announcement-not-negotiable"));
        assertThat(bidsOn(trip.getId())).isZero();
    }

    @Test
    @DisplayName("lot 4 : Shein (7-14) livrée à J+7, avant la fin du délai : 422 shopping-delivery-fixed, rien d'écrit ; "
            + "à J+14 : 201")
    void proposalBeforeTheEndRefused() throws Exception {
        AnnouncementEntity trip = trip(false);

        propose(sender().uid(), trip.getId(), proposal("STRIPE", shopping("shein", 7, null), new BigDecimal("50")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("shopping-delivery-fixed"))
                .andExpect(jsonPath("$.type").value(endsWith("/shopping-delivery-fixed")));
        assertThat(bidsOn(trip.getId())).isZero();

        propose(sender().uid(), trip.getId(), proposal("STRIPE", shopping("shein", 14, null), new BigDecimal("50")))
                .andExpect(status().isCreated());
    }

    // ── Espèces à la livraison (lot 4) ───────────────────────────────────────

    @Test
    @DisplayName("espèces à la livraison : 201, fil NEGOTIATING en espèces, aucun PaymentIntent ni paiement")
    void cashProposalOpensTheThread() throws Exception {
        AnnouncementEntity trip = trip(false);

        UUID bidId = bidId(propose(sender().uid(), trip.getId(), proposal("CASH", zara(), new BigDecimal("50")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("NEGOTIATING"))
                .andExpect(jsonPath("$.parcelKind").value("SHOPPING"))
                .andExpect(jsonPath("$.paymentMethod").value("CASH")));

        assertThat(bidStatus(bidId)).isEqualTo("NEGOTIATING");
        assertThat(payments(bidId)).isZero();
        verify(stripeGateway, never()).createPaymentIntent(any());
    }

    @Test
    @DisplayName("interrupteur cash-allowed éteint : proposition en espèces 422 shopping-cash-not-allowed, rien d'écrit")
    void cashProposalRefusedWhenSwitchedOff() throws Exception {
        doReturn(false).when(shoppingGate).cashAllowed();
        AnnouncementEntity trip = trip(false);

        propose(sender().uid(), trip.getId(), proposal("CASH", zara(), new BigDecimal("50")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("shopping-cash-not-allowed"));
        assertThat(bidsOn(trip.getId())).isZero();
    }

    @Test
    @DisplayName("accord en espèces : PENDING sans échéance de réponse, audit paymentMethod CASH, jamais AWAITING_PAYMENT")
    void cashAgreementWaitsForTheCommission() throws Exception {
        AnnouncementEntity trip = trip(false);
        Sender sender = sender();
        UUID bidId = proposeShopping(sender, trip, "CASH");
        consent(bidId);

        BidNegotiationResponse agreed = negotiationService.accept(bidId, travelerUid());

        assertThat(agreed.status()).isEqualTo("PENDING");
        assertThat(agreed.commissionDueBy()).isNull();
        assertThat(bidStatus(bidId)).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT pending_since IS NOT NULL FROM bids WHERE id = ?", Boolean.class,
                bidId)).isTrue();
        assertThat(jdbc.queryForObject("SELECT payload->>'paymentMethod' FROM audit_log WHERE entity_id = ? "
                + "AND action = 'BID_NEGOTIATION_ACCEPTED'", String.class, bidId)).isEqualTo("CASH");
        assertThat(payments(bidId)).isZero();
        verify(stripeGateway, never()).createPaymentIntent(any());
        // Aucun paiement en ligne possible pour un accord en espèces : le passage en caisse de l'accord est refusé.
        mockMvc.perform(post("/bids/{id}/negotiation/checkout", bidId).with(as(sender.uid())))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        verify(stripeGateway, never()).createPaymentIntent(any());
        assertThat(bidStatus(bidId)).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("interrupteur éteint pendant la discussion : l'accord en espèces passe quand même (création seulement)")
    void cashAgreementSurvivesTheSwitchTurnedOff() throws Exception {
        AnnouncementEntity trip = trip(false);
        UUID bidId = proposeShopping(sender(), trip, "CASH");
        consent(bidId);
        doReturn(false).when(shoppingGate).cashAllowed();

        BidNegotiationResponse agreed = negotiationService.accept(bidId, travelerUid());

        assertThat(agreed.status()).isEqualTo("PENDING");
        assertThat(agreed.commissionDueBy()).isNull();
        assertThat(bidStatus(bidId)).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("commission réglée au portefeuille : colis ACCEPTED, commission CHARGED")
    void commissionSettledAcceptsTheParcel() throws Exception {
        AnnouncementEntity trip = trip(false);
        UUID bidId = proposeShopping(sender(), trip, "CASH");
        consent(bidId);
        negotiationService.accept(bidId, travelerUid());
        fundTravelerWallet("500");

        mockMvc.perform(post("/bids/{id}/accept-with-commission", bidId).with(as(travelerUid())))
                .andExpect(status().isOk());

        assertThat(bidStatus(bidId)).isEqualTo("ACCEPTED");
        assertThat(jdbc.queryForObject("SELECT commission_status FROM bids WHERE id = ?", String.class, bidId))
                .isEqualTo("CHARGED");
        assertThat(walletBalance()).isLessThan(new BigDecimal("500"));

        // Refonte R3 : la discussion du colis est là dès la confirmation, vocaux ouverts, sans que personne n'écrive.
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("SELECT count(*) FROM conversations WHERE bid_id = ?", Long.class, bidId))
                        .isEqualTo(1L));
        mockMvc.perform(get("/conversations/bid/{id}", bidId).with(as(travelerUid())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.parcelKind").value("SHOPPING"))
                .andExpect(jsonPath("$.voiceAllowed").value(true));
    }

    @Test
    @DisplayName("solde insuffisant : 409, l'accord reste PENDING, rien de débité")
    void insufficientWalletKeepsTheAgreement() throws Exception {
        AnnouncementEntity trip = trip(false);
        UUID bidId = proposeShopping(sender(), trip, "CASH");
        consent(bidId);
        negotiationService.accept(bidId, travelerUid());
        fundTravelerWallet("0");

        mockMvc.perform(post("/bids/{id}/accept-with-commission", bidId).with(as(travelerUid())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value("INSUFFICIENT_WALLET"));

        assertThat(bidStatus(bidId)).isEqualTo("PENDING");
        assertThat(walletBalance()).isEqualByComparingTo("0");
        assertThat(jdbc.queryForObject("SELECT commission_status FROM bids WHERE id = ?", String.class, bidId))
                .isNotEqualTo("CHARGED");
    }

    @Test
    @DisplayName("adresse du voyageur cachée à l'expéditeur tant que la commission n'est pas réglée, servie en ACCEPTED")
    void senderSeesNoAddressUntilCommissionIsSettled() throws Exception {
        AnnouncementEntity trip = trip(false);
        Sender sender = sender();
        UUID bidId = proposeShopping(sender, trip, "CASH");
        consent(bidId);
        negotiationService.accept(bidId, travelerUid());

        JsonNode pending = readBid(sender.uid(), bidId);
        assertThat(pending.path("status").asText()).isEqualTo("PENDING");
        assertThat(pending.path("shopping").has("receptionAddress")).isFalse();
        assertThat(pending.toString()).doesNotContain("12 rue des Lilas");

        fundTravelerWallet("500");
        mockMvc.perform(post("/bids/{id}/accept-with-commission", bidId).with(as(travelerUid())))
                .andExpect(status().isOk());

        JsonNode accepted = readBid(sender.uid(), bidId);
        assertThat(accepted.path("status").asText()).isEqualTo("ACCEPTED");
        assertThat(accepted.path("shopping").path("receptionAddress").path("street").asText())
                .isEqualTo("12 rue des Lilas");
    }

    @Test
    @DisplayName("trajet passé à la carte seule pendant la discussion : accord en espèces 422 cash-not-accepted, fil inchangé")
    void cashAgreementRefusedWhenTheTripStoppedAcceptingCash() throws Exception {
        AnnouncementEntity trip = trip(false);
        UUID bidId = proposeShopping(sender(), trip, "CASH");
        consent(bidId);
        AnnouncementEntity reloaded = announcementRepository.findById(trip.getId()).orElseThrow();
        reloaded.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.STRIPE));
        announcementRepository.saveAndFlush(reloaded);

        mockMvc.perform(post("/bids/{id}/negotiation/accept", bidId).with(as(travelerUid()))
                        .header("Accept-Language", "fr"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("cash-not-accepted"))
                .andExpect(jsonPath("$.title").value("Espèces non acceptées"))
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString(
                        "retirez la proposition et refaites-la par carte ou Mobile Money")));

        assertThat(bidStatus(bidId)).isEqualTo("NEGOTIATING");
        assertThat(jdbc.queryForObject("SELECT negotiated_gross_eur FROM bids WHERE id = ?", BigDecimal.class,
                bidId)).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE entity_id = ? "
                + "AND action = 'BID_NEGOTIATION_ACCEPTED'", Long.class, bidId)).isZero();
    }

    @Test
    @DisplayName("colis ordinaire en espèces : l'accord ne relit pas le trajet (règles inchangées), PENDING")
    void ordinaryCashAgreementUnchanged() throws Exception {
        AnnouncementEntity trip = trip(true);
        Sender sender = sender();
        UUID bidId = negotiationService.propose(trip.getId(), sender.uid(),
                proposal("CASH", null, new BigDecimal("50")), new MockHttpServletRequest()).bidId();
        AnnouncementEntity reloaded = announcementRepository.findById(trip.getId()).orElseThrow();
        reloaded.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.STRIPE));
        announcementRepository.saveAndFlush(reloaded);

        negotiationService.accept(bidId, travelerUid());

        assertThat(bidStatus(bidId)).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("acheteur TRAVELER : 422 shopping-purchaser-not-supported ; SENDER et absent : 201")
    void purchaserTravelerRefused() throws Exception {
        AnnouncementEntity trip = trip(true);

        propose(sender().uid(), trip.getId(),
                proposal("STRIPE", shopping("zara", 7, "TRAVELER"), new BigDecimal("50")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("shopping-purchaser-not-supported"));
        assertThat(bidsOn(trip.getId())).isZero();

        propose(sender().uid(), trip.getId(), proposal("STRIPE", shopping("zara", 7, "SENDER"), new BigDecimal("50")))
                .andExpect(status().isCreated());
        propose(sender().uid(), trip.getId(), proposal("STRIPE", shopping("zara", 7, null), new BigDecimal("50")))
                .andExpect(status().isCreated());
    }

    @Test
    @DisplayName("acheteur et boutique de chaque article servis aux deux parties du fil")
    void purchaserAndItemMerchantServedToBothParties() throws Exception {
        AnnouncementEntity trip = trip(false);
        Sender sender = sender();

        UUID bidId = bidId(propose(sender.uid(), trip.getId(), proposal("STRIPE", zara(), new BigDecimal("50")))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.shoppingPurchaser").value("SENDER"))
                .andExpect(jsonPath("$.shoppingItems[0].merchantCode").value("zara"))
                .andExpect(jsonPath("$.shoppingItems[1].merchantCode").value("zara")));

        mockMvc.perform(get("/bids/{id}/negotiation", bidId).with(as(travelerUid())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.shoppingPurchaser").value("SENDER"))
                .andExpect(jsonPath("$.shoppingItems[1].merchantCode").value("zara"));
        assertThat(jdbc.queryForObject("SELECT purchaser FROM shopping_parcels WHERE bid_id = ?", String.class,
                bidId)).isEqualTo("SENDER");
    }

    // ── Tours ────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("fil shopping : 7 contre-offres alternées acceptées, jauge sans limite (maxRounds = tour + 1)")
    void shoppingCounterBeyondFiveRoundsAllowed() throws Exception {
        AnnouncementEntity trip = trip(false);
        Sender sender = sender();
        UUID bidId = proposeShopping(sender, trip, "STRIPE");
        consent(bidId);

        String[] amounts = {"70", "52", "68", "54", "66", "56", "64"};
        BidNegotiationResponse last = null;
        for (int i = 0; i < amounts.length; i++) {
            last = counter(i % 2 == 0 ? travelerUid() : sender.uid(), bidId, amounts[i]);
        }

        assertThat(last.round()).isEqualTo(8);
        assertThat(last.roundsLimited()).isFalse();
        assertThat(last.maxRounds()).isEqualTo(last.round() + 1);
        mockMvc.perform(post("/bids/{id}/negotiation/counter", bidId).with(as(sender.uid()))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"proposedTotalEur\": 58}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.round").value(9))
                .andExpect(jsonPath("$.roundsLimited").value(false));
    }

    @Test
    @DisplayName("colis ordinaire : toujours plafonné à 5 tours (409 negotiation-round-limit-reached)")
    void ordinaryCounterStillCappedAtFive() {
        AnnouncementEntity trip = trip(true);
        Sender sender = sender();
        UUID bidId = negotiationService.propose(trip.getId(), sender.uid(),
                proposal("STRIPE", null, new BigDecimal("50")), new MockHttpServletRequest()).bidId();

        counter(travelerUid(), bidId, "70");
        counter(sender.uid(), bidId, "52");
        counter(travelerUid(), bidId, "68");
        BidNegotiationResponse fifth = counter(sender.uid(), bidId, "54");
        assertThat(fifth.round()).isEqualTo(5);
        assertThat(fifth.roundsLimited()).isTrue();
        assertThat(fifth.maxRounds()).isEqualTo(5);

        assertRefused(() -> counter(travelerUid(), bidId, "66"), HttpStatus.CONFLICT,
                "negotiation-round-limit-reached");
    }

    @Test
    @DisplayName("21e contre-offre d'un auteur dans l'heure : 429 negotiation-rate-limited ; l'accord reste possible")
    void twentyFirstMessageInAnHourIsRateLimited() throws Exception {
        AnnouncementEntity trip = trip(false);
        Sender sender = sender();
        UUID bidId = proposeShopping(sender, trip, "STRIPE");
        consent(bidId);

        // Proposition + 19 contre-offres de l'expéditeur = 20 messages ; le voyageur répond à chacune.
        for (int i = 0; i < 20; i++) {
            counter(travelerUid(), bidId, String.valueOf(100 + i));
            if (i < 19) {
                counter(sender.uid(), bidId, String.valueOf(60 + i));
            }
        }

        mockMvc.perform(post("/bids/{id}/negotiation/counter", bidId).with(as(sender.uid()))
                        .header("Accept-Language", "fr")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"proposedTotalEur\": 99}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("negotiation-rate-limited"));
        // L'accord n'est pas compté : l'expéditeur conclut au prix du voyageur malgré le garde-fou.
        negotiationService.accept(bidId, sender.uid());
        assertThat(bidStatus(bidId)).isEqualTo("AWAITING_PAYMENT");
    }

    // ── Après l'accord : chemins de paiement inchangés ───────────────────────

    @Test
    @DisplayName("carte : accord → AWAITING_PAYMENT sans paiement, puis /negotiation/checkout ouvre le séquestre")
    void acceptThenCardCheckoutUnchanged() throws Exception {
        AnnouncementEntity trip = trip(false);
        Sender sender = sender();
        UUID bidId = proposeShopping(sender, trip, "STRIPE");
        consent(bidId);

        negotiationService.accept(bidId, travelerUid());
        assertThat(bidStatus(bidId)).isEqualTo("AWAITING_PAYMENT");
        verify(stripeGateway, never()).createPaymentIntent(any());

        mockMvc.perform(post("/bids/{id}/negotiation/checkout", bidId).with(as(sender.uid())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.clientSecret").value("secret_nego_shopping"));
        verify(stripeGateway, times(1)).createPaymentIntent(any());
    }

    // ── Paiement de l'accord : « Transport payé » au voyageur (recette staging du 15/12) ─────────────

    /**
     * L'app de l'expéditeur paie dans la feuille Stripe puis confirme ({@code POST /bids/{id}/confirm-payment}) ; le
     * webhook n'arrive pas (staging) ou après. Le voyageur reçoit une seule notification « Transport payé »
     * ({@code bid_negotiation_message} + {@code event=PAYMENT_RECEIVED}, que son fil ouvert relit), jamais « Nouvelle
     * demande d'envoi », et rien de plus quand la confirmation est rejouée. Sans jeton FCM : aucune erreur.
     */
    private void assertPaymentReceivedOnceAfterCardConfirmation(Sender sender, UUID bidId) throws Exception {
        mockMvc.perform(post("/bids/{id}/negotiation/checkout", bidId).with(as(sender.uid())))
                .andExpect(status().isOk());
        String piId = jdbc.queryForObject("SELECT payment_intent_id FROM bids WHERE id = ?", String.class, bidId);
        PaymentIntent authorized = new PaymentIntent();
        authorized.setId(piId);
        authorized.setStatus("requires_capture");
        when(stripeGateway.retrievePaymentIntent(piId)).thenReturn(authorized);

        mockMvc.perform(post("/bids/{id}/confirm-payment", bidId).with(as(sender.uid())))
                .andExpect(status().isOk());

        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(paymentReceivedNotifications(travelerId, bidId)).isEqualTo(1));
        assertThat(jdbc.queryForObject("SELECT title FROM notifications WHERE user_id = ? AND data->>'event' = "
                + "'PAYMENT_RECEIVED'", String.class, travelerId)).isEqualTo("Transport payé");

        // Confirmation rejouée (double tap, reprise de l'app) : rien de plus, jamais de « Nouvelle demande ».
        mockMvc.perform(post("/bids/{id}/confirm-payment", bidId).with(as(sender.uid())))
                .andExpect(status().isOk());
        org.awaitility.Awaitility.await().during(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(3)).until(() ->
                paymentReceivedNotifications(travelerId, bidId) == 1
                        && notificationsOfType(travelerId, "BID_CREATED") == 0);
        assertThat(paymentReceivedNotifications(sender.id(), bidId)).isZero();
    }

    private long paymentReceivedNotifications(UUID userId, UUID bidId) {
        return jdbc.queryForObject("SELECT count(*) FROM notifications WHERE user_id = ? "
                + "AND type = 'bid_negotiation_message' AND data->>'event' = 'PAYMENT_RECEIVED' "
                + "AND data->>'bidId' = ?", Long.class, userId, bidId.toString());
    }

    private long notificationsOfType(UUID userId, String type) {
        return jdbc.queryForObject("SELECT count(*) FROM notifications WHERE user_id = ? AND type = ?",
                Long.class, userId, type);
    }

    @Test
    @DisplayName("achat en ligne, accord payé par carte : une seule notification « Transport payé » au voyageur")
    void shoppingAgreementPaidByCardNotifiesTravelerOnce() throws Exception {
        AnnouncementEntity trip = trip(false);
        Sender sender = sender();
        UUID bidId = proposeShopping(sender, trip, "STRIPE");
        consent(bidId);
        negotiationService.accept(bidId, travelerUid());
        assertThat(bidStatus(bidId)).isEqualTo("AWAITING_PAYMENT");

        assertPaymentReceivedOnceAfterCardConfirmation(sender, bidId);
        // Acceptation automatique (accord de réception donné) : la capture passe par le bouchon, jamais par Stripe.
        verify(escrowCapture, org.mockito.Mockito.timeout(10_000))
                .ensureCaptured(any(), org.mockito.ArgumentMatchers.eq("bid-accepted"));
    }

    @Test
    @DisplayName("colis ordinaire, accord payé par carte : même notification « Transport payé », une seule fois")
    void ordinaryAgreementPaidByCardNotifiesTravelerOnce() throws Exception {
        AnnouncementEntity trip = trip(true);
        Sender sender = sender();
        UUID bidId = negotiationService.propose(trip.getId(), sender.uid(),
                proposal("STRIPE", null, new BigDecimal("50")), new MockHttpServletRequest()).bidId();
        negotiationService.accept(bidId, travelerUid());
        assertThat(bidStatus(bidId)).isEqualTo("AWAITING_PAYMENT");

        assertPaymentReceivedOnceAfterCardConfirmation(sender, bidId);
        assertThat(bidStatus(bidId)).isEqualTo("PAYMENT_ESCROWED");
    }

    @Test
    @DisplayName("accord carte en attente de paiement : nouvelle proposition du même expéditeur → 409 shopping-agreement-pending, l'accord reste")
    void agreedCardBidIsNeverErasedByANewProposal() throws Exception {
        AnnouncementEntity trip = trip(false);
        Sender sender = sender();
        UUID bidId = proposeShopping(sender, trip, "STRIPE");
        consent(bidId);
        negotiationService.accept(bidId, travelerUid());
        assertThat(bidStatus(bidId)).isEqualTo("AWAITING_PAYMENT");

        propose(sender.uid(), trip.getId(), proposal("STRIPE", zara(), new BigDecimal("50")))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("shopping-agreement-pending"));

        assertThat(bidStatus(bidId)).isEqualTo("AWAITING_PAYMENT");
        assertThat(jdbc.queryForObject("SELECT deleted_at IS NULL FROM bids WHERE id = ?", Boolean.class, bidId))
                .isTrue();
        assertThat(jdbc.queryForObject("SELECT negotiated_gross_eur FROM bids WHERE id = ?", BigDecimal.class,
                bidId)).isNotNull();
        assertThat(bidsOn(trip.getId())).isEqualTo(1);
    }

    @Test
    @DisplayName("Mobile Money : accord → AWAITING_PAYMENT, paiement pawaPay en attente au prix négocié")
    void acceptMobileMoneyUnchanged() throws Exception {
        UserEntity traveler = userRepository.findById(travelerId).orElseThrow();
        traveler.setMobileMoneyStatus(MobileMoneyPayoutStatus.ACTIVE);
        traveler.setMobileMoneyMsisdn("221771234567");
        traveler.setMobileMoneyProvider("ORANGE_SEN");
        traveler.setMobileMoneyCountry("SN");
        traveler.setMobileMoneyCurrency("XOF");
        traveler.setMobileMoneyCurrencyList(List.of("XOF"));
        userRepository.saveAndFlush(traveler);
        AnnouncementEntity trip = trip(false);
        trip.setCurrency("XOF");
        trip.setPricePerKg(new BigDecimal("5000"));
        trip.setAcceptedPaymentMethods(EnumSet.of(PaymentMethod.MOBILE_MONEY));
        AnnouncementEntity xofTrip = announcementRepository.saveAndFlush(trip);
        Sender sender = sender();

        BidNegotiationStartRequest body = new BidNegotiationStartRequest(new BigDecimal("5"), "Vêtements", "OTHER",
                "Awa", "+221771234567", true, "MOBILE_MONEY", "+221771234567", "SN", null, new BigDecimal("30000"),
                null, null, null, null, null, null, null, zara(), new BigDecimal("40000"), null);
        UUID bidId = negotiationService.propose(xofTrip.getId(), sender.uid(), body, new MockHttpServletRequest())
                .bidId();
        assertThat(payments(bidId)).isZero();
        consent(bidId);

        negotiationService.accept(bidId, travelerUid());

        assertThat(bidStatus(bidId)).isEqualTo("AWAITING_PAYMENT");
        Map<String, Object> payment = jdbc.queryForMap(
                "SELECT rail, status, amount, currency FROM payments WHERE bid_id = ?", bidId);
        assertThat(payment.get("rail")).isEqualTo("PAWAPAY");
        assertThat(payment.get("status")).isEqualTo("PENDING");
        assertThat((BigDecimal) payment.get("amount")).isEqualByComparingTo("30000");
        verify(stripeGateway, never()).createPaymentIntent(any());
    }

    // ── Formulaire classique ─────────────────────────────────────────────────

    /** Corps d'un build 1188 sur /bids/checkout : bloc shopping sans purchaser ni boutique par article. */
    private ObjectNode legacyCheckoutBody(UUID tripId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("announcementId", tripId);
        body.put("weightKg", 5);
        body.put("description", "Vêtements");
        body.put("contentCategory", "OTHER");
        body.put("recipientName", "Awa");
        body.put("recipientPhone", "+221771234567");
        body.put("disclaimerSigned", true);
        body.put("parcelValue", VALUE);
        ObjectNode json = objectMapper.valueToTree(body);
        ObjectNode shopping = json.putObject("shopping");
        shopping.put("merchantCode", "zara");
        shopping.put("merchantName", "Zara");
        shopping.put("expectedDeliveryDate", LocalDate.now(ZoneOffset.UTC).plusDays(7).toString());
        shopping.putArray("items").addObject().put("name", "Robe midi satinée").put("productUrl", ROBE_URL);
        return json;
    }

    @Test
    @DisplayName("corps d'un build 1188 sur /bids/checkout : accepté tant que le formulaire classique est ouvert")
    void legacyBodyWithoutPurchaserAccepted() throws Exception {
        AnnouncementEntity trip = trip(true);
        Sender sender = sender();

        mockMvc.perform(post("/bids/checkout").with(as(sender.uid()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(legacyCheckoutBody(trip.getId()))))
                .andExpect(status().isCreated());
        assertThat(jdbc.queryForObject("SELECT sp.purchaser FROM shopping_parcels sp JOIN bids b ON b.id = sp.bid_id "
                + "WHERE b.announcement_id = ?", String.class, trip.getId())).isEqualTo("SENDER");
    }

    @Test
    @DisplayName("formulaire classique fermé : 422 shopping-classic-path-closed sur les deux routes, la discussion reste")
    void classicPathClosedWhenDisabled() throws Exception {
        doReturn(false).when(shoppingGate).classicPathEnabled();
        AnnouncementEntity trip = trip(true);
        Sender sender = sender();

        Map<String, Object> firm = new LinkedHashMap<>();
        firm.put("weightKg", 5);
        firm.put("description", "Vêtements");
        firm.put("contentCategory", "OTHER");
        firm.put("recipientName", "Awa");
        firm.put("recipientPhone", "+221771234567");
        firm.put("disclaimerSigned", true);
        firm.put("paymentMethod", "STRIPE");
        firm.put("parcelValue", VALUE);
        ObjectNode firmJson = objectMapper.valueToTree(firm);
        firmJson.set("shopping", legacyCheckoutBody(trip.getId()).get("shopping"));

        mockMvc.perform(post("/announcements/{id}/bids", trip.getId()).with(as(sender.uid()))
                        .header("Accept-Language", "en")
                        .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(firmJson)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("shopping-classic-path-closed"));
        mockMvc.perform(post("/bids/checkout").with(as(sender.uid()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(legacyCheckoutBody(trip.getId()))))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("shopping-classic-path-closed"));
        assertThat(bidsOn(trip.getId())).isZero();
        verify(stripeGateway, never()).createPaymentIntent(any());

        propose(sender.uid(), trip.getId(), proposal("STRIPE", zara(), new BigDecimal("50")))
                .andExpect(status().isCreated());
    }
}
