package com.yadony.api.shopping;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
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

import static com.yadony.api.shopping.ShoppingBidFixtures.firmOffer;
import static com.yadony.api.shopping.ShoppingBidFixtures.proposal;
import static com.yadony.api.shopping.ShoppingBidFixtures.shopping;
import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.endsWith;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Le transport d'un achat en ligne se paie comme d'habitude (carte, espèces, Mobile Money) ; ce qui compte, c'est que
 * l'expéditeur ne voie l'adresse du voyageur, donc ne commande chez le marchand, qu'une fois la demande acceptée par le
 * voyageur. Parcours réels par HTTP sur PostgreSQL embarqué : demande en espèces jusqu'à l'acceptation (commission
 * prélevée au portefeuille du voyageur), refus d'une demande et d'une discussion de prix, et panier montré aux deux
 * parties dès la demande.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
@TestPropertySource(properties = "yadony.shopping.enabled=true")
@DisplayName("Achat en ligne : adresse du voyageur après son acceptation seulement, panier montré dès la demande (Postgres)")
class ShoppingAddressBeforeAcceptanceIT {

    private static final String STREET = "12 rue des Lilas";
    private static final String PARCEL_NAME = "Awa Diallo";
    private static final String TRAVELER_PHONE = "+221770009911";
    private static final BigDecimal VALUE = new BigDecimal("40");

    private static EmbeddedPostgres postgres;

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired BidService bidService;
    @Autowired BidNegotiationService bidNegotiationService;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired WalletAccountRepository walletAccountRepository;
    @Autowired JdbcTemplate jdbc;

    @MockitoBean StripeGateway stripeGateway;
    @MockitoBean FirebaseContactService firebaseContact;
    @MockitoBean StorageService storage;

    private ShoppingBidFixtures fx;
    private AnnouncementEntity trip;
    private ShoppingBidFixtures.Sender sender;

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
    void setUp() {
        fx = new ShoppingBidFixtures(jdbc, announcementRepository);
        trip = fx.planeTrip(10);
        sender = fx.sender();
        when(firebaseContact.getContact(anyString()))
                .thenReturn(new FirebaseContactService.Contact(TRAVELER_PHONE, null));
        when(storage.generatePresignedUrl(anyString(), org.mockito.ArgumentMatchers.any(Duration.class)))
                .thenAnswer(call -> "https://r2.test/signed/" + call.getArgument(0));
    }

    // ── Décor ────────────────────────────────────────────────────────────────

    private static RequestPostProcessor as(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    /**
     * Demande d'achat en ligne en espèces d'avant le lot 3 (les espèces sont refusées à la création depuis) : offre ferme
     * créée par carte, puis passée en espèces en base, comme une demande déjà là au déploiement.
     */
    private UUID legacyCashShoppingBid() {
        UUID bidId = bidService.createBid(trip.getId(), sender.uid(), firmOffer("STRIPE", shopping(3), VALUE),
                new MockHttpServletRequest()).id();
        jdbc.update("UPDATE bids SET payment_method = 'CASH' WHERE id = ?", bidId);
        return bidId;
    }

    private void consent(UUID bidId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("label", "Chez moi");
        body.put("street", STREET);
        body.put("postalCode", "75019");
        body.put("city", "Paris");
        body.put("country", "FR");
        body.put("recipientName", PARCEL_NAME);
        body.put("consent", true);
        mockMvc.perform(put("/bids/{id}/shopping/reception-consent", bidId).with(as(fx.travelerUid()))
                        .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isOk());
    }

    private String read(String uid, UUID bidId) throws Exception {
        return mockMvc.perform(get("/bids/{id}", bidId).with(as(uid)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private String readThread(String uid, UUID bidId) throws Exception {
        return mockMvc.perform(get("/bids/{id}/negotiation", bidId).with(as(uid)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private static void assertNoAddress(String body) {
        assertThat(body).doesNotContain(STREET).doesNotContain("Lilas").doesNotContain("75019")
                .doesNotContain(PARCEL_NAME).doesNotContain(TRAVELER_PHONE);
    }

    private Object revealedAt(UUID bidId) {
        return jdbc.queryForMap("SELECT address_revealed_at FROM shopping_parcels WHERE bid_id = ?", bidId)
                .get("address_revealed_at");
    }

    private long revealAudits(UUID bidId) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE entity_id = ? "
                + "AND action = 'SHOPPING_ADDRESS_REVEALED'", Long.class, bidId);
    }

    private String bidStatus(UUID bidId) {
        return jdbc.queryForObject("SELECT status FROM bids WHERE id = ?", String.class, bidId);
    }

    private void fundTravelerWallet() {
        WalletAccountEntity wallet = new WalletAccountEntity();
        wallet.setUserId(fx.travelerId);
        wallet.setCurrency("EUR");
        wallet.setBalance(new BigDecimal("500"));
        walletAccountRepository.saveAndFlush(wallet);
    }

    private BigDecimal walletBalance() {
        return jdbc.queryForObject("SELECT balance FROM wallet_accounts WHERE user_id = ? AND currency = 'EUR'",
                BigDecimal.class, fx.travelerId);
    }

    // ── Espèces : invisible avant l'acceptation, visible dès ACCEPTED ────────

    @Test
    @DisplayName("espèces : adresse invisible tant que le voyageur n'a pas accepté, servie dès ACCEPTED, jamais le téléphone")
    void cashAddressAppearsOnlyOnceTheTravelerAccepted() throws Exception {
        UUID bidId = legacyCashShoppingBid();
        fundTravelerWallet();

        // Sans accord de réception, l'acceptation en espèces est refusée avant tout prélèvement.
        mockMvc.perform(post("/bids/{id}/accept-with-commission", bidId).with(as(fx.travelerUid())))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("shopping-reception-consent-required"))
                .andExpect(jsonPath("$.type").value(endsWith("/shopping-reception-consent-required")));
        assertThat(bidStatus(bidId)).isEqualTo("PENDING");
        assertThat(walletBalance()).isEqualByComparingTo("500");

        consent(bidId);
        String pending = read(sender.uid(), bidId);
        assertNoAddress(pending);
        assertThat(objectMapper.readTree(pending).path("shopping").path("consentGiven").asBoolean()).isTrue();
        assertThat(objectMapper.readTree(pending).path("shopping").has("receptionAddress")).isFalse();
        assertThat(revealedAt(bidId)).isNull();

        mockMvc.perform(post("/bids/{id}/accept-with-commission", bidId).with(as(fx.travelerUid())))
                .andExpect(status().isOk());
        assertThat(bidStatus(bidId)).isEqualTo("ACCEPTED");

        String accepted = read(sender.uid(), bidId);
        JsonNode address = objectMapper.readTree(accepted).path("shopping").path("receptionAddress");
        assertThat(address.path("street").asText()).isEqualTo(STREET);
        assertThat(address.path("recipientName").asText()).isEqualTo(PARCEL_NAME);
        assertThat(accepted).doesNotContain(TRAVELER_PHONE);
        assertThat(revealedAt(bidId)).isNotNull();
        assertThat(revealAudits(bidId)).isEqualTo(1L);
    }

    // ── Refus : aucune adresse, jamais ───────────────────────────────────────

    @Test
    @DisplayName("demande refusée par le voyageur après son accord de réception : aucune adresse, au détail ni en liste")
    void rejectedRequestNeverExposesTheAddress() throws Exception {
        UUID bidId = legacyCashShoppingBid();
        consent(bidId);

        mockMvc.perform(put("/bids/{id}/reject", bidId).with(as(fx.travelerUid()))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Pas de place\"}"))
                .andExpect(status().isOk());

        assertThat(bidStatus(bidId)).isEqualTo("REJECTED");
        assertNoAddress(read(sender.uid(), bidId));
        assertNoAddress(mockMvc.perform(get("/bids/me").with(as(sender.uid())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertThat(revealedAt(bidId)).isNull();
        assertThat(revealAudits(bidId)).isZero();
    }

    @Test
    @DisplayName("discussion refusée par le voyageur : ni adresse ni paiement, et l'expéditeur propose sur un autre trajet")
    void rejectedNegotiationNeverExposesTheAddress() throws Exception {
        UUID bidId = bidNegotiationService.propose(trip.getId(), sender.uid(),
                proposal("STRIPE", shopping(3), VALUE), new MockHttpServletRequest()).bidId();
        consent(bidId);

        bidNegotiationService.reject(bidId, fx.travelerUid());

        assertThat(bidStatus(bidId)).isEqualTo("NEGOTIATION_CLOSED");
        assertNoAddress(read(sender.uid(), bidId));
        assertNoAddress(readThread(sender.uid(), bidId));
        assertThat(revealedAt(bidId)).isNull();
        assertThat(revealAudits(bidId)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM payments WHERE bid_id = ?", Long.class, bidId))
                .isZero();

        AnnouncementEntity other = fx.planeTrip(12);
        UUID retry = bidNegotiationService.propose(other.getId(), sender.uid(),
                proposal("STRIPE", shopping(3), VALUE), new MockHttpServletRequest()).bidId();
        assertThat(bidStatus(retry)).isEqualTo("NEGOTIATING");
        assertThat(fx.bidRow(retry).get("parcel_kind")).isEqualTo("SHOPPING");
    }

    // ── Le panier, montré aux deux parties ───────────────────────────────────

    @Test
    @DisplayName("panier : lien et capture signée servis au voyageur et à l'expéditeur, dans la discussion et sur la fiche")
    void cartIsShownToBothPartiesFromTheRequest() throws Exception {
        String key = "bids/" + sender.id() + "/1700000000_cart.jpg";
        UUID bidId = bidNegotiationService.propose(trip.getId(), sender.uid(),
                proposal("STRIPE", shopping(3, ShoppingBidFixtures.CART_URL, key), VALUE),
                new MockHttpServletRequest()).bidId();
        consent(bidId);

        for (String uid : List.of(fx.travelerUid(), sender.uid())) {
            JsonNode thread = objectMapper.readTree(readThread(uid, bidId));
            assertThat(thread.path("shoppingCartUrl").asText()).isEqualTo(ShoppingBidFixtures.CART_URL);
            assertThat(thread.path("shoppingCartCaptureUrl").asText()).isEqualTo("https://r2.test/signed/" + key);

            String bidBody = read(uid, bidId);
            JsonNode shoppingView = objectMapper.readTree(bidBody).path("shopping");
            assertThat(shoppingView.path("cartUrl").asText()).isEqualTo(ShoppingBidFixtures.CART_URL);
            assertThat(shoppingView.path("cartCaptureUrl").asText()).isEqualTo("https://r2.test/signed/" + key);
        }
        // La discussion ne porte jamais l'adresse, même pour le voyageur qui l'a donnée.
        assertNoAddress(readThread(fx.travelerUid(), bidId));
        assertNoAddress(read(sender.uid(), bidId));
    }
}
