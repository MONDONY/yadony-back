package com.yadony.api.shopping;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidNegotiationService;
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
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.hamcrest.Matchers.endsWith;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Drapeau {@code yadony.shopping.enabled} éteint, par HTTP : seule la création d'un colis achat en ligne (bloc
 * {@code shopping}) est fermée, en 404 {@code feature-disabled} et sans rien écrire. Un achat déjà créé (drapeau allumé
 * puis éteint) continue de vivre : accord de réception, commandes, réception et carton orphelin répondent comme
 * drapeau allumé, sinon un colis payé ne pourrait plus être reçu (scan, déclarations et absences lui sont refusés).
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
@TestPropertySource(properties = "yadony.shopping.enabled=false")
@DisplayName("Colis achat en ligne par HTTP, drapeau éteint (Postgres)")
class ShoppingHttpFlagOffIT {

    private static EmbeddedPostgres postgres;

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidNegotiationService bidNegotiationService;
    @Autowired JdbcTemplate jdbc;

    @MockitoBean StripeGateway stripeGateway;
    @MockitoBean FirebaseContactService firebaseContact;
    @MockitoBean StorageService storage;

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
        when(storage.generatePresignedUrl(anyString(), any(Duration.class)))
                .thenAnswer(call -> "https://r2.test/signed/" + call.getArgument(0));
    }

    private static RequestPostProcessor as(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    private record Existing(UUID bidId, ShoppingBidFixtures.Sender sender) {}

    /**
     * Achat en ligne créé quand le drapeau était allumé, écrit en base (la création est fermée drapeau éteint) : offre
     * {@code SHOPPING} dans le statut voulu, fiche dans l'état voulu.
     */
    private Existing existingShoppingBid(String status, String state, boolean consented) {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender sender = fx.sender();
        UUID bidId = bidNegotiationService.propose(trip.getId(), sender.uid(),
                ShoppingBidFixtures.proposal("STRIPE", null, new BigDecimal("40")), new MockHttpServletRequest())
                .bidId();
        jdbc.update("UPDATE bids SET parcel_kind = 'SHOPPING', status = ?, awaiting_payment_expires_at = NULL "
                + "WHERE id = ?", status, bidId);
        jdbc.update("""
                INSERT INTO shopping_parcels (id, bid_id, state, merchant_code, merchant_name, expected_delivery_date,
                                              consent_at, reception_label, reception_street, reception_postal_code,
                                              reception_city, reception_country, reception_recipient_name,
                                              created_at, updated_at)
                VALUES (?, ?, ?, 'zara', 'Zara', CURRENT_DATE + 3, CASE WHEN ? THEN now() END,
                        'Chez moi', '12 rue des Lilas', '75019', 'Paris', 'FR', 'Fatou Sylla', now(), now())
                """, UUID.randomUUID(), bidId, state, consented);
        return new Existing(bidId, sender);
    }

    private String parcelState(UUID bidId) {
        return jdbc.queryForObject("SELECT state FROM shopping_parcels WHERE bid_id = ?", String.class, bidId);
    }

    @Test
    @DisplayName("création avec bloc shopping : 404 feature-disabled en problem+json, aucun colis")
    void creationAnswers404FeatureDisabled() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        ObjectNode body = objectMapper.valueToTree(
                ShoppingBidFixtures.proposal("STRIPE", null, new BigDecimal("40")));
        ObjectNode shopping = body.putObject("shopping");
        shopping.put("merchantName", "Zara");
        shopping.put("expectedDeliveryDate", LocalDate.now(ZoneOffset.UTC).plusDays(3).toString());

        mockMvc.perform(post("/announcements/{id}/bids/negotiation", trip.getId()).with(as(fx.sender().uid()))
                        .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("feature-disabled"))
                .andExpect(jsonPath("$.type").value(endsWith("/feature-disabled")));

        assertThat(fx.bids(trip.getId())).isZero();
        assertThat(fx.shoppingRowsOnTrip(trip.getId())).isZero();
    }

    @Test
    @DisplayName("accord de réception sur un achat existant : enregistré drapeau éteint")
    void receptionConsentOnAnExistingParcelWorks() throws Exception {
        Existing parcel = existingShoppingBid("NEGOTIATING", "AWAITING_CONSENT", false);

        mockMvc.perform(put("/bids/{id}/shopping/reception-consent", parcel.bidId())
                        .with(as(fx.travelerUid()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"street\":\"12 rue de Paris\",\"postalCode\":\"75010\",\"city\":\"Paris\","
                                + "\"country\":\"FR\",\"recipientName\":\"Awa Diallo\",\"consent\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("CONSENTED"));

        assertThat(parcelState(parcel.bidId())).isEqualTo("CONSENTED");
    }

    @Test
    @DisplayName("commandes de l'expéditeur sur un achat accepté : créée, corrigée, retirée drapeau éteint")
    void ordersOnAnExistingParcelWork() throws Exception {
        Existing parcel = existingShoppingBid("ACCEPTED", "CONSENTED", true);
        String body = "{\"orderNumber\":\"ZA-1\",\"amount\":39.90,\"currency\":\"EUR\"}";
        RequestPostProcessor sender = authentication(new UsernamePasswordAuthenticationToken(parcel.sender().uid(),
                null, List.of(new SimpleGrantedAuthority("ROLE_SENDER"))));

        String created = mockMvc.perform(post("/bids/{id}/shopping/orders", parcel.bidId()).with(sender)
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.shopping.orders.length()").value(1))
                .andReturn().getResponse().getContentAsString();
        String orderId = objectMapper.readTree(created).path("shopping").path("orders").get(0).path("id").asText();

        mockMvc.perform(put("/bids/{id}/shopping/orders/{orderId}", parcel.bidId(), orderId).with(sender)
                        .contentType(MediaType.APPLICATION_JSON).content(body.replace("ZA-1", "ZA-2")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.shopping.orders[0].orderNumber").value("ZA-2"));
        mockMvc.perform(delete("/bids/{id}/shopping/orders/{orderId}", parcel.bidId(), orderId).with(sender))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.shopping.orders.length()").value(0));
    }

    @Test
    @DisplayName("réception du voyageur sur un achat accepté : remise faite drapeau éteint")
    void receptionOnAnExistingParcelWorks() throws Exception {
        Existing parcel = existingShoppingBid("ACCEPTED", "CONSENTED", true);
        String body = "{\"photoKeys\":[\"tracking/" + parcel.bidId() + "/1700000000_DEPART.jpg\"],"
                + "\"weightKg\":2.5,\"conform\":true}";

        mockMvc.perform(post("/bids/{id}/shopping/reception", parcel.bidId()).with(as(fx.travelerUid()))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("HANDED_OVER"))
                .andExpect(jsonPath("$.shopping.state").value("RECEIVED"));
    }

    @Test
    @DisplayName("carton arrivé après l'annulation d'un achat existant : déclaré drapeau éteint")
    void strayArrivalOnAnExistingParcelWorks() throws Exception {
        Existing parcel = existingShoppingBid("CANCELLED", "CLOSED", true);
        jdbc.update("UPDATE shopping_parcels SET address_revealed_at = now() WHERE bid_id = ?", parcel.bidId());

        mockMvc.perform(post("/bids/{id}/shopping/stray-arrival", parcel.bidId()).with(as(fx.travelerUid()))
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk());

        assertThat(jdbc.queryForObject("SELECT stray_arrival_at IS NOT NULL FROM shopping_parcels WHERE bid_id = ?",
                Boolean.class, parcel.bidId())).isTrue();
    }

    @Test
    @DisplayName("offre inconnue : la réponse normale (404 bid-not-found), jamais feature-disabled")
    void unknownBidAnswersItsNormalErrorNotFeatureDisabled() throws Exception {
        UUID bidId = UUID.randomUUID();

        mockMvc.perform(post("/bids/{id}/shopping/stray-arrival", bidId).with(as(fx.travelerUid()))
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("bid-not-found"));
        mockMvc.perform(post("/bids/{id}/shopping/orders", bidId).with(as(fx.sender().uid()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderNumber\":\"ZA-1\",\"amount\":39.90,\"currency\":\"EUR\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("bid-not-found"));
    }

    @Test
    @DisplayName("colis ordinaire : la réception répond comme drapeau allumé (404 shopping-parcel-not-found)")
    void standardBidAnswersShoppingParcelNotFound() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        UUID bidId = bidNegotiationService.propose(trip.getId(), fx.sender().uid(),
                ShoppingBidFixtures.proposal("STRIPE", null, new BigDecimal("40")), new MockHttpServletRequest())
                .bidId();
        jdbc.update("UPDATE bids SET status = 'ACCEPTED', awaiting_payment_expires_at = NULL WHERE id = ?", bidId);
        String body = "{\"photoKeys\":[\"tracking/" + bidId + "/1.jpg\"],\"weightKg\":2.5,\"conform\":true}";

        mockMvc.perform(post("/bids/{id}/shopping/reception", bidId).with(as(fx.travelerUid()))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("shopping-parcel-not-found"));
    }
}
