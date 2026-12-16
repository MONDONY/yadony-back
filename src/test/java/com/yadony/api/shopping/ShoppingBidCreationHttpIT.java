package com.yadony.api.shopping;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.payments.StripeGateway;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Création d'un colis achat en ligne par HTTP : le bloc {@code shopping} (date en ISO) de
 * {@code POST /announcements/{id}/bids/negotiation} crée un colis {@code SHOPPING}, drapeau éteint la même requête
 * répond 404 {@code feature-disabled}, les espèces à la livraison passent par la proposition (lot 4) et jamais par
 * l'offre ferme, la preuve du panier
 * (lien HTTPS ou capture) est obligatoire et servie dans la discussion. Les règles de fond sont
 * dans {@link ShoppingBidCreationIT}, ici seul le contrat HTTP est vérifié.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
@TestPropertySource(properties = {"yadony.shopping.enabled=true", "yadony.shopping.cash-allowed=true"})
@DisplayName("Création d'un colis achat en ligne par HTTP (Postgres)")
class ShoppingBidCreationHttpIT {

    private static EmbeddedPostgres postgres;

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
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
    void setUp() {
        fx = new ShoppingBidFixtures(jdbc, announcementRepository);
    }

    private static RequestPostProcessor as(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"))));
    }

    /**
     * Proposition de prix JSON, bloc shopping écrit à la main : la date arrive en texte ISO, comme de l'app. Lien du
     * panier et un article de la sélection (la preuve, lot 2b).
     */
    private String proposalJson(String paymentMethod) throws Exception {
        return proposalJson(paymentMethod, ShoppingBidFixtures.CART_URL, true);
    }

    /** Idem avec le lien du panier voulu ({@code null} : pas de lien), sans article ni capture. */
    private String proposalJson(String paymentMethod, String cartUrl) throws Exception {
        return proposalJson(paymentMethod, cartUrl, false);
    }

    private String proposalJson(String paymentMethod, String cartUrl, boolean withItem) throws Exception {
        return withShopping(objectMapper.valueToTree(
                ShoppingBidFixtures.proposal(paymentMethod, null, new BigDecimal("40"))), cartUrl, withItem);
    }

    /** Offre ferme JSON (formulaire classique), même bloc shopping que la proposition. */
    private String firmOfferJson(String paymentMethod) throws Exception {
        return withShopping(objectMapper.valueToTree(
                ShoppingBidFixtures.firmOffer(paymentMethod, null, new BigDecimal("40"))),
                ShoppingBidFixtures.CART_URL, true);
    }

    private String withShopping(ObjectNode body, String cartUrl, boolean withItem) throws Exception {
        ObjectNode shopping = body.putObject("shopping");
        shopping.put("merchantCode", "zara");
        shopping.put("merchantName", "Zara");
        shopping.put("expectedDeliveryDate", LocalDate.now(ZoneOffset.UTC).plusDays(7).toString());
        if (cartUrl != null) {
            shopping.put("cartUrl", cartUrl);
        }
        if (withItem) {
            shopping.putArray("items").addObject()
                    .put("name", "Robe midi satinée")
                    .put("productUrl", "https://www.zara.com/fr/fr/robe-midi-p02731.html");
        }
        return objectMapper.writeValueAsString(body);
    }

    private ResultActions propose(String senderUid, UUID tripId, String json) throws Exception {
        return mockMvc.perform(post("/announcements/{id}/bids/negotiation", tripId).with(as(senderUid))
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    @Test
    @DisplayName("bloc shopping avec date ISO : 201, colis SHOPPING et fiche AWAITING_CONSENT")
    void shoppingBlockCreatesAShoppingBid() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender sender = fx.sender();

        String response = propose(sender.uid(), trip.getId(), proposalJson("STRIPE"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        UUID bidId = UUID.fromString(objectMapper.readTree(response).get("bidId").asText());
        assertThat(fx.bidRow(bidId).get("parcel_kind")).isEqualTo("SHOPPING");
        assertThat(fx.shoppingRows(bidId)).singleElement().satisfies(row -> {
            assertThat(row.get("state")).isEqualTo("AWAITING_CONSENT");
            assertThat(row.get("merchant_name")).isEqualTo("Zara");
            assertThat(row.get("expected_delivery_date"))
                    .hasToString(LocalDate.now(ZoneOffset.UTC).plusDays(7).toString());
        });
    }

    @Test
    @DisplayName("offre ferme en espèces : 422 shopping-cash-not-allowed en problem+json (FR et EN), rien d'écrit")
    void cashFirmOfferIsRefused() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);

        mockMvc.perform(post("/announcements/{id}/bids", trip.getId()).with(as(fx.sender().uid()))
                        .header("Accept-Language", "fr")
                        .contentType(MediaType.APPLICATION_JSON).content(firmOfferJson("CASH")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("shopping-cash-not-allowed"))
                .andExpect(jsonPath("$.detail").value(containsString("Les espèces ne sont pas disponibles")));
        mockMvc.perform(post("/announcements/{id}/bids", trip.getId()).with(as(fx.sender().uid()))
                        .header("Accept-Language", "en")
                        .contentType(MediaType.APPLICATION_JSON).content(firmOfferJson("CASH")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.detail").value(containsString("Cash isn't available")));

        assertThat(fx.bids(trip.getId())).isZero();
    }

    @Test
    @DisplayName("proposition en espèces à la livraison (lot 4) : 201, fil NEGOTIATING en espèces")
    void cashProposalOpensTheThread() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);

        propose(fx.sender().uid(), trip.getId(), proposalJson("CASH"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("NEGOTIATING"))
                .andExpect(jsonPath("$.paymentMethod").value("CASH"));

        assertThat(fx.bids(trip.getId())).isEqualTo(1);
    }

    @Test
    @DisplayName("la discussion montre le panier : shoppingCartUrl servi, shoppingCartCaptureUrl absent sans capture")
    void negotiationResponseCarriesTheCartLink() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);

        propose(fx.sender().uid(), trip.getId(), proposalJson("STRIPE"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.shoppingCartUrl").value(ShoppingBidFixtures.CART_URL))
                .andExpect(jsonPath("$.shoppingCartCaptureUrl").doesNotExist());
    }

    @Test
    @DisplayName("sans preuve du panier : 422 shopping-cart-proof-required en problem+json (FR et EN), rien d'écrit")
    void missingCartProofAnswers422() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);

        mockMvc.perform(post("/announcements/{id}/bids/negotiation", trip.getId()).with(as(fx.sender().uid()))
                        .header("Accept-Language", "fr")
                        .contentType(MediaType.APPLICATION_JSON).content(proposalJson("STRIPE", null)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("shopping-cart-proof-required"))
                .andExpect(jsonPath("$.type").value(endsWith("/shopping-cart-proof-required")))
                .andExpect(jsonPath("$.detail").value(containsString("panier")));
        mockMvc.perform(post("/announcements/{id}/bids/negotiation", trip.getId()).with(as(fx.sender().uid()))
                        .header("Accept-Language", "en")
                        .contentType(MediaType.APPLICATION_JSON).content(proposalJson("STRIPE", null)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.detail").value(containsString("cart")));

        assertThat(fx.bids(trip.getId())).isZero();
    }

    @Test
    @DisplayName("lien du panier en http : 422 shopping-invalid-cart-url en problem+json, rien d'écrit")
    void httpCartUrlAnswers422() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);

        mockMvc.perform(post("/announcements/{id}/bids/negotiation", trip.getId()).with(as(fx.sender().uid()))
                        .header("Accept-Language", "fr")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(proposalJson("STRIPE", "http://www.zara.com/fr/cart")))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("shopping-invalid-cart-url"))
                .andExpect(jsonPath("$.detail").value(containsString("https://")));

        assertThat(fx.bids(trip.getId())).isZero();
    }
}
