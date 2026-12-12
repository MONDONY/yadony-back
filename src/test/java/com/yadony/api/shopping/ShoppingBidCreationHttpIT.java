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
import static org.hamcrest.Matchers.endsWith;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Création d'un colis achat en ligne par HTTP : le bloc {@code shopping} (date en ISO) de
 * {@code POST /announcements/{id}/bids/negotiation} crée un colis {@code SHOPPING}, drapeau éteint la même requête
 * répond 404 {@code feature-disabled}, un paiement en espèces 422 {@code shopping-card-only}. Les règles de fond sont
 * dans {@link ShoppingBidCreationIT}, ici seul le contrat HTTP est vérifié.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
@TestPropertySource(properties = "yadony.shopping.enabled=true")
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

    /** Proposition de prix JSON, bloc shopping écrit à la main : la date arrive en texte ISO, comme de l'app. */
    private String proposalJson(String paymentMethod) throws Exception {
        ObjectNode body = objectMapper.valueToTree(
                ShoppingBidFixtures.proposal(paymentMethod, null, new BigDecimal("40")));
        ObjectNode shopping = body.putObject("shopping");
        shopping.put("merchantCode", "zara");
        shopping.put("merchantName", "Zara");
        shopping.put("expectedDeliveryDate", LocalDate.now(ZoneOffset.UTC).plusDays(3).toString());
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
                    .hasToString(LocalDate.now(ZoneOffset.UTC).plusDays(3).toString());
        });
    }

    @Test
    @DisplayName("paiement en espèces : 422 shopping-card-only en problem+json, rien d'écrit")
    void cashAnswers422CardOnly() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);

        propose(fx.sender().uid(), trip.getId(), proposalJson("CASH"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("shopping-card-only"))
                .andExpect(jsonPath("$.type").value(endsWith("/shopping-card-only")));

        assertThat(fx.bids(trip.getId())).isZero();
        assertThat(fx.shoppingRowsOnTrip(trip.getId())).isZero();
    }
}
