package com.yadony.api.shopping;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stripe.model.PaymentIntent;
import com.stripe.param.PaymentIntentCreateParams;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.payments.StripeGateway;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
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
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Articles de la sélection par HTTP (lot 2b), sur PostgreSQL embarqué : sur chacune des trois routes de création, deux
 * articles sans capture du panier suffisent ; le voyageur et l'expéditeur lisent les articles (image en URL signée) sur
 * la fiche et dans la discussion de prix ; un tiers n'obtient rien ; le corps d'un build 1186 (capture + lien, sans
 * {@code items}) passe toujours. Lot 2c : quantité et précisions de chaque article servies aux deux parties (fiche et fil
 * de négociation) ; le corps du build #952, sans l'une ni l'autre, vaut quantité 1 et aucune précision.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
@TestPropertySource(properties = "yadony.shopping.enabled=true")
@DisplayName("Articles de la sélection dans les demandes d'achat en ligne, par HTTP (Postgres)")
class ShoppingItemsCreationIT {

    private static final BigDecimal VALUE = new BigDecimal("40");
    private static final String ROBE_URL = "https://www.zara.com/fr/fr/robe-midi-p02731.html";
    private static final String PULL_URL = "https://www.zara.com/fr/fr/pull-col-rond-p01234.html";

    private static EmbeddedPostgres postgres;

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired JdbcTemplate jdbc;

    @MockitoBean StripeGateway stripeGateway;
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
    void setUp() throws Exception {
        fx = new ShoppingBidFixtures(jdbc, announcementRepository);
        // Stripe simulé (route de paiement par carte) : l'intention créée reste relisible, encore à payer.
        Map<String, PaymentIntent> created = new ConcurrentHashMap<>();
        when(stripeGateway.createPaymentIntent(any())).thenAnswer(inv -> {
            PaymentIntentCreateParams params = inv.getArgument(0);
            PaymentIntent pi = new PaymentIntent();
            pi.setId("pi_items_" + UUID.randomUUID());
            pi.setClientSecret("secret_items");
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
    }

    // ── Décor ────────────────────────────────────────────────────────────────

    private static RequestPostProcessor as(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_SENDER"), new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }

    private enum Route { NEGOTIATION, FIRM_OFFER, CHECKOUT }

    /** Corps de la route, bloc shopping écrit à la main (date en texte ISO, comme de l'app). */
    private ObjectNode body(Route route, UUID tripId) {
        Object request = switch (route) {
            case NEGOTIATION -> ShoppingBidFixtures.proposal("STRIPE", null, VALUE);
            case FIRM_OFFER -> ShoppingBidFixtures.firmOffer("STRIPE", null, VALUE);
            case CHECKOUT -> ShoppingBidFixtures.checkout(tripId, null, VALUE);
        };
        ObjectNode body = objectMapper.valueToTree(request);
        ObjectNode shopping = body.putObject("shopping");
        shopping.put("merchantCode", "zara");
        shopping.put("merchantName", "Zara");
        shopping.put("expectedDeliveryDate", LocalDate.now(ZoneOffset.UTC).plusDays(7).toString());
        return body;
    }

    /** Deux articles de la sélection, sans capture ni lien du panier : la robe avec son image, le pull sans. */
    private static void twoItems(ObjectNode body, UUID senderId) {
        ArrayNode items = ((ObjectNode) body.get("shopping")).putArray("items");
        ObjectNode robe = items.addObject();
        robe.put("name", "Robe midi satinée");
        robe.put("priceAmount", new BigDecimal("39.95"));
        robe.put("priceCurrency", "EUR");
        robe.put("productUrl", ROBE_URL);
        robe.put("imageKey", "bids/" + senderId + "/" + UUID.randomUUID() + ".jpg");
        ObjectNode pull = items.addObject();
        pull.put("name", "Pull col rond");
        pull.put("productUrl", PULL_URL);
    }

    private ResultActions create(Route route, UUID tripId, String senderUid, ObjectNode body) throws Exception {
        String path = switch (route) {
            case NEGOTIATION -> "/announcements/" + tripId + "/bids/negotiation";
            case FIRM_OFFER -> "/announcements/" + tripId + "/bids";
            case CHECKOUT -> "/bids/checkout";
        };
        return mockMvc.perform(post(path).with(as(senderUid)).header("Accept-Language", "fr")
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)));
    }

    private UUID createdBidId(Route route, ResultActions result) throws Exception {
        String json = result.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return UUID.fromString(objectMapper.readTree(json).get(route == Route.FIRM_OFFER ? "id" : "bidId").asText());
    }

    private UUID createWithTwoItems(Route route, AnnouncementEntity trip, ShoppingBidFixtures.Sender sender)
            throws Exception {
        ObjectNode body = body(route, trip.getId());
        twoItems(body, sender.id());
        return createdBidId(route, create(route, trip.getId(), sender.uid(), body));
    }

    private List<String> liveItemNames(UUID bidId) {
        return jdbc.queryForList("SELECT name FROM shopping_parcel_items WHERE bid_id = ? AND deleted_at IS NULL "
                + "ORDER BY position", String.class, bidId);
    }

    // ── Création ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("trois routes : deux articles sans capture ni lien suffisent, enregistrés dans l'ordre")
    void itemsAloneCreateTheRequestOnTheThreeRoutes() throws Exception {
        for (Route route : Route.values()) {
            AnnouncementEntity trip = fx.planeTrip(10);
            UUID bidId = createWithTwoItems(route, trip, fx.sender());

            assertThat(fx.bidRow(bidId).get("parcel_kind")).as(route.name()).isEqualTo("SHOPPING");
            assertThat(liveItemNames(bidId)).as(route.name()).containsExactly("Robe midi satinée", "Pull col rond");
            assertThat(fx.shoppingRows(bidId)).as(route.name()).singleElement().satisfies(row -> {
                assertThat(row.get("cart_url")).isNull();
                assertThat(row.get("cart_capture_key")).isNull();
            });
        }
    }

    @Test
    @DisplayName("lecture : le voyageur et l'expéditeur lisent les articles (image signée), un tiers est refusé, le fil les porte")
    void partiesReadTheItems_thirdPartyIsRefused_threadCarriesThem() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender sender = fx.sender();
        UUID bidId = createWithTwoItems(Route.NEGOTIATION, trip, sender);

        mockMvc.perform(get("/bids/{id}", bidId).with(as(fx.travelerUid())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.shopping.items.length()").value(2))
                .andExpect(jsonPath("$.shopping.items[0].name").value("Robe midi satinée"))
                .andExpect(jsonPath("$.shopping.items[0].position").value(0))
                .andExpect(jsonPath("$.shopping.items[0].priceAmount").value(39.95))
                .andExpect(jsonPath("$.shopping.items[0].priceCurrency").value("EUR"))
                .andExpect(jsonPath("$.shopping.items[0].productUrl").value(ROBE_URL))
                .andExpect(jsonPath("$.shopping.items[0].imageUrl").value(startsWith("https://")))
                .andExpect(jsonPath("$.shopping.items[1].name").value("Pull col rond"))
                .andExpect(jsonPath("$.shopping.items[1].imageUrl").doesNotExist());
        mockMvc.perform(get("/bids/{id}", bidId).with(as(sender.uid())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.shopping.items.length()").value(2));

        // Un tiers ne lit pas le colis : refusé avant toute fiche, aucun article ne sort.
        mockMvc.perform(get("/bids/{id}", bidId).with(as(fx.sender().uid())))
                .andExpect(status().isForbidden())
                .andExpect(content().string(not(containsString("Pull col rond"))));

        for (String uid : List.of(fx.travelerUid(), sender.uid())) {
            mockMvc.perform(get("/bids/{id}/negotiation", bidId).with(as(uid)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.shoppingItems.length()").value(2))
                    .andExpect(jsonPath("$.shoppingItems[1].name").value("Pull col rond"));
        }
    }

    // ── Quantité et précisions (lot 2c) ──────────────────────────────────────

    @Test
    @DisplayName("quantité 2 et précisions « M, bleu » : servies à l'expéditeur et au voyageur, sur la fiche et dans le fil")
    void itemsServeQuantityAndOptionsToBothParties() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender sender = fx.sender();
        ObjectNode body = body(Route.NEGOTIATION, trip.getId());
        ArrayNode items = ((ObjectNode) body.get("shopping")).putArray("items");
        items.addObject().put("name", "Robe midi satinée").put("priceAmount", new BigDecimal("39.95"))
                .put("priceCurrency", "EUR").put("productUrl", ROBE_URL).put("quantity", 2).put("options", " M,  bleu ");
        items.addObject().put("name", "Pull col rond").put("productUrl", PULL_URL);

        UUID bidId = createdBidId(Route.NEGOTIATION, create(Route.NEGOTIATION, trip.getId(), sender.uid(), body));

        assertThat(fx.itemRows(bidId)).satisfiesExactly(
                robe -> assertThat(robe).containsEntry("quantity", 2).containsEntry("options", "M, bleu"),
                pull -> assertThat(pull).containsEntry("quantity", 1).containsEntry("options", null));
        for (String uid : List.of(fx.travelerUid(), sender.uid())) {
            mockMvc.perform(get("/bids/{id}", bidId).with(as(uid)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.shopping.items[0].quantity").value(2))
                    .andExpect(jsonPath("$.shopping.items[0].options").value("M, bleu"))
                    .andExpect(jsonPath("$.shopping.items[1].quantity").value(1))
                    .andExpect(jsonPath("$.shopping.items[1].options").doesNotExist());
            mockMvc.perform(get("/bids/{id}/negotiation", bidId).with(as(uid)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.shoppingItems[0].quantity").value(2))
                    .andExpect(jsonPath("$.shoppingItems[0].options").value("M, bleu"))
                    .andExpect(jsonPath("$.shoppingItems[1].quantity").value(1));
        }
    }

    @Test
    @DisplayName("corps du build #952 (articles sans quantity ni options) : 201, quantité 1 et précisions absentes, sur la fiche et dans le fil")
    void legacyBodyWithoutQuantityServesOne() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender sender = fx.sender();
        ObjectNode body = body(Route.NEGOTIATION, trip.getId());
        twoItems(body, sender.id());
        assertThat(objectMapper.writeValueAsString(body.get("shopping"))).doesNotContain("quantity", "options");

        UUID bidId = createdBidId(Route.NEGOTIATION, create(Route.NEGOTIATION, trip.getId(), sender.uid(), body));

        assertThat(fx.itemRows(bidId)).hasSize(2).allSatisfy(row ->
                assertThat(row).containsEntry("quantity", 1).containsEntry("options", null));
        mockMvc.perform(get("/bids/{id}", bidId).with(as(fx.travelerUid())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.shopping.items[0].name").value("Robe midi satinée"))
                .andExpect(jsonPath("$.shopping.items[0].quantity").value(1))
                .andExpect(jsonPath("$.shopping.items[0].options").doesNotExist())
                .andExpect(jsonPath("$.shopping.items[1].quantity").value(1));
        mockMvc.perform(get("/bids/{id}/negotiation", bidId).with(as(sender.uid())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.shoppingItems[0].quantity").value(1))
                .andExpect(jsonPath("$.shoppingItems[0].options").doesNotExist());
    }

    @Test
    @DisplayName("quantité 100 ou précisions de 121 caractères : 422 shopping-invalid-item, message qui cite les bornes, rien d'écrit")
    void quantityOrOptionsOutOfBoundsAreRefused() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender sender = fx.sender();
        for (ObjectNode item : List.of(
                objectMapper.createObjectNode().put("quantity", 100),
                objectMapper.createObjectNode().put("quantity", 0),
                objectMapper.createObjectNode().put("options", "a".repeat(121)))) {
            ObjectNode body = body(Route.NEGOTIATION, trip.getId());
            ((ObjectNode) body.get("shopping")).putArray("items").addObject()
                    .put("name", "Robe midi satinée").put("productUrl", ROBE_URL).setAll(item);

            create(Route.NEGOTIATION, trip.getId(), sender.uid(), body)
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("shopping-invalid-item"))
                    .andExpect(jsonPath("$.detail").value(containsString("1 à 99")))
                    .andExpect(jsonPath("$.detail").value(containsString("120 caractères")))
                    .andExpect(jsonPath("$.detail").value(not(containsString("a".repeat(20)))));
        }
        assertThat(fx.bids(trip.getId())).isZero();
    }

    // ── Compatibilité et refus ───────────────────────────────────────────────

    @Test
    @DisplayName("build 1186 (capture + lien, sans items) : 201, lien et capture servis, liste d'articles vide")
    void legacyBodyWithoutItemsIsStillAccepted() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender sender = fx.sender();
        ObjectNode body = body(Route.NEGOTIATION, trip.getId());
        ObjectNode shopping = (ObjectNode) body.get("shopping");
        shopping.put("cartUrl", ShoppingBidFixtures.CART_URL);
        shopping.put("cartCaptureKey", "bids/" + sender.id() + "/1700000000_cart.jpg");

        UUID bidId = createdBidId(Route.NEGOTIATION, create(Route.NEGOTIATION, trip.getId(), sender.uid(), body));

        mockMvc.perform(get("/bids/{id}", bidId).with(as(fx.travelerUid())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.shopping.cartUrl").value(ShoppingBidFixtures.CART_URL))
                .andExpect(jsonPath("$.shopping.cartCaptureUrl").value(startsWith("https://")))
                .andExpect(jsonPath("$.shopping.items").isArray())
                .andExpect(jsonPath("$.shopping.items").isEmpty());
        assertThat(liveItemNames(bidId)).isEmpty();
    }

    /**
     * Prix hostile écrit tel quel dans le JSON. Deux remparts, chacun en coût borné : la lecture du corps
     * ({@code JacksonConfig.BoundedBigDecimalDeserializer}, échelle au plus 18 et 15 chiffres entiers) répond 400
     * {@code malformed-request} pour un exposant démesuré ; dans ces bornes, le port refuse en 422
     * {@code shopping-invalid-item} une échelle hors de [-10 ; 10] ou plus de deux décimales. Jamais de 500.
     */
    @Test
    @Timeout(5)
    @DisplayName("prix hostile dans le JSON brut : 400 malformed-request (1E-300000000, 1E+300000000) ou 422 shopping-invalid-item (1E-15, 39.955), vite, jamais 500")
    void extremePriceExponentsAreRefusedQuickly() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender sender = fx.sender();
        for (String price : List.of("1E-300000000", "1E+300000000", "1E-15", "39.955")) {
            ObjectNode body = body(Route.NEGOTIATION, trip.getId());
            ((ObjectNode) body.get("shopping")).putArray("items").addObject()
                    .put("name", "Robe midi satinée").put("priceAmount", "__PRICE__").put("priceCurrency", "EUR")
                    .put("productUrl", ROBE_URL);
            // Le nombre est écrit tel quel dans le corps, comme un client hostile l'enverrait (pas de texte entre
            // guillemets, pas de 300 millions de zéros).
            String json = objectMapper.writeValueAsString(body).replace("\"__PRICE__\"", price);
            assertThat(json).contains("\"priceAmount\":" + price);

            ResultActions result = mockMvc.perform(post("/announcements/" + trip.getId() + "/bids/negotiation")
                            .with(as(sender.uid())).contentType(MediaType.APPLICATION_JSON).content(json))
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
            if (price.startsWith("1E+3") || price.startsWith("1E-3")) {
                result.andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.type").value(endsWith("/malformed-request")));
            } else {
                result.andExpect(status().isUnprocessableEntity())
                        .andExpect(jsonPath("$.code").value("shopping-invalid-item"));
            }
        }
        assertThat(fx.bids(trip.getId())).isZero();
    }

    @Test
    @DisplayName("lien du panier seul : 422 shopping-cart-proof-required ; 21 articles : 422 shopping-too-many-items ; rien d'écrit")
    void cartUrlAloneOrTooManyItemsAreRefused() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender sender = fx.sender();

        ObjectNode linkOnly = body(Route.NEGOTIATION, trip.getId());
        ((ObjectNode) linkOnly.get("shopping")).put("cartUrl", ShoppingBidFixtures.CART_URL);
        create(Route.NEGOTIATION, trip.getId(), sender.uid(), linkOnly)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("shopping-cart-proof-required"))
                .andExpect(jsonPath("$.detail").value(containsString("article")));

        ObjectNode tooMany = body(Route.NEGOTIATION, trip.getId());
        ArrayNode items = ((ObjectNode) tooMany.get("shopping")).putArray("items");
        for (int i = 0; i < 21; i++) {
            items.addObject().put("name", "Article " + i).put("productUrl", ROBE_URL);
        }
        create(Route.NEGOTIATION, trip.getId(), sender.uid(), tooMany)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("shopping-too-many-items"))
                .andExpect(jsonPath("$.detail").value(containsString("20")));

        assertThat(fx.bids(trip.getId())).isZero();
    }
}
