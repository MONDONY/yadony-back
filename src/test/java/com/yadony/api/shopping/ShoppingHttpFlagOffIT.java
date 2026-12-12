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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Drapeau {@code yadony.shopping.enabled} éteint, par HTTP : la création d'un colis achat en ligne (bloc
 * {@code shopping} de la proposition de prix) et l'accord de réception du voyageur répondent 404
 * {@code feature-disabled} en {@code application/problem+json}, sans rien écrire.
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
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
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
    @DisplayName("accord de réception du voyageur : 404 feature-disabled en problem+json")
    void receptionConsentAnswers404FeatureDisabled() throws Exception {
        mockMvc.perform(put("/bids/{id}/shopping/reception-consent", UUID.randomUUID())
                        .with(as(fx.travelerUid()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"street\":\"12 rue de Paris\",\"postalCode\":\"75010\",\"city\":\"Paris\","
                                + "\"country\":\"FR\",\"recipientName\":\"Awa Diallo\",\"consent\":true}"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("feature-disabled"))
                .andExpect(jsonPath("$.type").value(endsWith("/feature-disabled")));
    }

    @Test
    @DisplayName("commandes de l'expéditeur (création, modification, suppression) : 404 feature-disabled en problem+json")
    void ordersAnswer404FeatureDisabled() throws Exception {
        UUID bidId = UUID.randomUUID();
        String uid = fx.sender().uid();
        String body = "{\"orderNumber\":\"ZA-1\",\"amount\":39.90,\"currency\":\"EUR\"}";

        for (var request : List.of(
                post("/bids/{id}/shopping/orders", bidId).content(body),
                put("/bids/{id}/shopping/orders/{orderId}", bidId, UUID.randomUUID()).content(body),
                delete("/bids/{id}/shopping/orders/{orderId}", bidId, UUID.randomUUID()))) {
            mockMvc.perform(request.with(authentication(new UsernamePasswordAuthenticationToken(uid, null,
                            List.of(new SimpleGrantedAuthority("ROLE_SENDER")))))
                            .contentType(MediaType.APPLICATION_JSON))
                    .andExpect(status().isNotFound())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("feature-disabled"))
                    .andExpect(jsonPath("$.type").value(endsWith("/feature-disabled")));
        }
    }

    @Test
    @DisplayName("carton arrivé après l'annulation : 404 feature-disabled en problem+json")
    void strayArrivalAnswers404FeatureDisabled() throws Exception {
        mockMvc.perform(post("/bids/{id}/shopping/stray-arrival", UUID.randomUUID()).with(as(fx.travelerUid()))
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("feature-disabled"))
                .andExpect(jsonPath("$.type").value(endsWith("/feature-disabled")));
    }

    @Test
    @DisplayName("réception du voyageur : 404 feature-disabled en problem+json")
    void receptionAnswers404FeatureDisabled() throws Exception {
        UUID bidId = UUID.randomUUID();
        String body = "{\"photoKeys\":[\"tracking/" + bidId + "/1.jpg\"],\"weightKg\":2.5,\"conform\":true}";

        mockMvc.perform(post("/bids/{id}/shopping/reception", bidId).with(as(fx.travelerUid()))
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("feature-disabled"))
                .andExpect(jsonPath("$.type").value(endsWith("/feature-disabled")));
    }
}
