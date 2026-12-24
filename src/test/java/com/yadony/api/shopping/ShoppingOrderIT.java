package com.yadony.api.shopping;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidNegotiationService;
import com.yadony.api.payments.StripeGateway;
import com.yadony.api.shopping.events.ShoppingFirstOrderRecordedEvent;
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
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yadony.api.shopping.ShoppingBidFixtures.proposal;
import static com.yadony.api.shopping.ShoppingBidFixtures.shopping;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Commandes de l'expéditeur d'un colis achat en ligne ({@code POST/PUT/DELETE /bids/{id}/shopping/orders}) sur
 * PostgreSQL embarqué : réservées à l'expéditeur du colis, ouvertes seulement à {@code ACCEPTED} et tant que le colis
 * n'est pas reçu, dix au plus, lien de suivi en HTTPS, capture d'écran rangée sous le préfixe de l'expéditeur
 * ({@code bids/{senderId}/}). Chaque route répond le colis à jour.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
@RecordApplicationEvents
@TestPropertySource(properties = "yadony.shopping.enabled=true")
@DisplayName("Commandes de l'expéditeur d'un colis achat en ligne (Postgres)")
class ShoppingOrderIT {

    private static final String TRAVELER_PHONE = "+221770009911";

    private static EmbeddedPostgres postgres;

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired BidNegotiationService bidNegotiationService;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired JdbcTemplate jdbc;
    @Autowired ApplicationEvents events;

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

    private static RequestPostProcessor as(String uid, String... roles) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                Arrays.stream(roles).map(r -> new SimpleGrantedAuthority("ROLE_" + r)).toList()));
    }

    private static RequestPostProcessor asSender(String uid) {
        return as(uid, "SENDER");
    }

    /** Colis achat en ligne accordé par le voyageur (fiche {@code CONSENTED}), placé dans le statut voulu. */
    private UUID shoppingBid(String status) {
        // Un trajet et un expéditeur neufs à chaque colis : un expéditeur n'a qu'une demande en cours par trajet.
        trip = fx.planeTrip(10);
        sender = fx.sender();
        return shoppingBidOn(trip, sender, status);
    }

    private UUID shoppingBidOn(AnnouncementEntity onTrip, ShoppingBidFixtures.Sender by, String status) {
        UUID bidId = bidNegotiationService.propose(onTrip.getId(), by.uid(),
                proposal("STRIPE", shopping(7), new BigDecimal("40")), new MockHttpServletRequest()).bidId();
        jdbc.update("""
                UPDATE shopping_parcels
                SET state = 'CONSENTED', consent_at = now(), reception_label = 'Chez moi',
                    reception_street = '12 rue des Lilas', reception_postal_code = '75019',
                    reception_city = 'Paris', reception_country = 'FR', reception_recipient_name = 'Fatou Sylla'
                WHERE bid_id = ?
                """, bidId);
        jdbc.update("UPDATE bids SET status = ?, awaiting_payment_expires_at = NULL WHERE id = ?", status, bidId);
        return bidId;
    }

    private Map<String, Object> order(String number) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("orderNumber", number);
        body.put("amount", new BigDecimal("39.90"));
        body.put("currency", "EUR");
        body.put("expectedDeliveryDate", LocalDate.now(ZoneOffset.UTC).plusDays(4).toString());
        body.put("trackingUrl", "https://suivi.test/colis/ZA123");
        return body;
    }

    private ResultActions add(String uid, UUID bidId, Map<String, Object> body) throws Exception {
        return add(asSender(uid), bidId, body);
    }

    private ResultActions add(RequestPostProcessor user, UUID bidId, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post("/bids/{id}/shopping/orders", bidId).with(user)
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)));
    }

    private ResultActions replace(String uid, UUID bidId, UUID orderId, Map<String, Object> body) throws Exception {
        return mockMvc.perform(put("/bids/{id}/shopping/orders/{orderId}", bidId, orderId).with(asSender(uid))
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)));
    }

    private ResultActions remove(String uid, UUID bidId, UUID orderId) throws Exception {
        return mockMvc.perform(delete("/bids/{id}/shopping/orders/{orderId}", bidId, orderId).with(asSender(uid)));
    }

    private UUID addOk(UUID bidId, String number) throws Exception {
        String body = add(sender.uid(), bidId, order(number)).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        JsonNode orders = objectMapper.readTree(body).path("shopping").path("orders");
        for (JsonNode node : orders) {
            if (number.equals(node.path("orderNumber").asText())) {
                return UUID.fromString(node.path("id").asText());
            }
        }
        throw new AssertionError("commande " + number + " absente de la réponse : " + body);
    }

    private long liveOrders(UUID bidId) {
        return jdbc.queryForObject("SELECT count(*) FROM shopping_orders WHERE bid_id = ? AND deleted_at IS NULL",
                Long.class, bidId);
    }

    private long allOrders(UUID bidId) {
        return jdbc.queryForObject("SELECT count(*) FROM shopping_orders WHERE bid_id = ?", Long.class, bidId);
    }

    private List<String> orderAudits(UUID bidId) {
        return jdbc.queryForList("""
                SELECT COALESCE(payload::text, '') FROM audit_log
                WHERE entity_id = ? AND action = 'SHOPPING_ORDER_RECORDED'
                """, String.class, bidId);
    }

    private List<ShoppingFirstOrderRecordedEvent> firstOrderEvents() {
        return events.stream(ShoppingFirstOrderRecordedEvent.class).toList();
    }

    private JsonNode readBid(String uid, UUID bidId, String... roles) throws Exception {
        String body = mockMvc.perform(get("/bids/{id}", bidId).with(as(uid, roles)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body);
    }

    // ── Création ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("senderAddsOrderOnAcceptedBid : 201, colis à jour, audit sans numéro ni montant, voyageur prévenu une fois")
    void senderAddsOrderOnAcceptedBid() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        Map<String, Object> body = order("ZA-100");
        body.put("captureKey", "bids/" + sender.id() + "/capture-1.jpg");

        add(sender.uid(), bidId, body)
                .andExpect(status().isCreated())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value(bidId.toString()))
                .andExpect(jsonPath("$.parcelKind").value("SHOPPING"))
                .andExpect(jsonPath("$.shopping.orders.length()").value(1))
                .andExpect(jsonPath("$.shopping.orders[0].orderNumber").value("ZA-100"))
                .andExpect(jsonPath("$.shopping.orders[0].amount").value(39.90))
                .andExpect(jsonPath("$.shopping.orders[0].currency").value("EUR"))
                .andExpect(jsonPath("$.shopping.orders[0].trackingUrl").value("https://suivi.test/colis/ZA123"))
                .andExpect(jsonPath("$.shopping.orders[0].captureUrl")
                        .value("https://r2.test/signed/bids/" + sender.id() + "/capture-1.jpg"));

        assertThat(liveOrders(bidId)).isEqualTo(1);
        assertThat(orderAudits(bidId)).singleElement().satisfies(payload -> assertThat(payload)
                .contains("ACCEPTED").doesNotContain("ZA-100").doesNotContain("39.9").doesNotContain("suivi.test")
                .doesNotContain("capture-1"));
        assertThat(firstOrderEvents()).singleElement().satisfies(event -> {
            assertThat(event.bidId()).isEqualTo(bidId);
            assertThat(event.senderId()).isEqualTo(sender.id());
            assertThat(event.travelerId()).isEqualTo(fx.travelerId);
        });

        // Une seconde commande ne prévient plus le voyageur.
        addOk(bidId, "ZA-101");
        assertThat(firstOrderEvents()).hasSize(1);
        assertThat(orderAudits(bidId)).hasSize(2);
    }

    @Test
    @DisplayName("devise en minuscules, espaces autour du numéro, lien vide et capture vide : normalisés")
    void inputIsNormalised() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        Map<String, Object> body = order("  ZA-7  ");
        body.put("currency", "eur");
        body.put("trackingUrl", "  ");
        body.put("captureKey", " ");

        add(sender.uid(), bidId, body).andExpect(status().isCreated())
                .andExpect(jsonPath("$.shopping.orders[0].orderNumber").value("ZA-7"))
                .andExpect(jsonPath("$.shopping.orders[0].currency").value("EUR"))
                .andExpect(jsonPath("$.shopping.orders[0].trackingUrl").doesNotExist())
                .andExpect(jsonPath("$.shopping.orders[0].captureUrl").doesNotExist());
    }

    @Test
    @DisplayName("orderBeforePaymentIsLocked : avant l'acceptation, après la fin ou une fois le colis reçu, 409 shopping-orders-locked")
    void orderBeforePaymentIsLocked() throws Exception {
        for (String status : List.of("NEGOTIATING", "PENDING", "AWAITING_PAYMENT", "PAYMENT_ESCROWED",
                "HANDED_OVER", "COMPLETED", "CANCELLED")) {
            UUID bidId = shoppingBid(status);

            add(sender.uid(), bidId, order("ZA-1")).andExpect(status().isConflict())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("shopping-orders-locked"));

            assertThat(allOrders(bidId)).as("rien d'écrit, statut " + status).isZero();
        }
        assertThat(firstOrderEvents()).isEmpty();

        // Colis accepté mais déjà reçu par le voyageur : plus de commande.
        for (String state : List.of("RECEIVED", "PROBLEM", "RECEIVED_DEFERRED", "CLOSED")) {
            UUID bidId = shoppingBid("ACCEPTED");
            jdbc.update("UPDATE shopping_parcels SET state = ?, received_at = now() WHERE bid_id = ?", state, bidId);

            add(sender.uid(), bidId, order("ZA-2")).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("shopping-orders-locked"));
            assertThat(allOrders(bidId)).as("rien d'écrit, état " + state).isZero();
        }
    }

    @Test
    @DisplayName("colis reporté (pas encore reçu) : l'expéditeur peut encore enregistrer une commande")
    void deferredParcelStillAcceptsOrders() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        jdbc.update("UPDATE shopping_parcels SET state = 'DEFERRED', deferred_at = now() WHERE bid_id = ?", bidId);

        add(sender.uid(), bidId, order("ZA-3")).andExpect(status().isCreated());
    }

    @Test
    @DisplayName("travelerCannotAddOrder : le voyageur et un autre expéditeur reçoivent 403, rien d'écrit")
    void travelerCannotAddOrder() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        ShoppingBidFixtures.Sender stranger = fx.sender();

        // Voyageur seul : refusé par le rôle ; voyageur qui cumule le rôle expéditeur : refusé par le contrôle du colis.
        add(as(fx.travelerUid(), "TRAVELER"), bidId, order("ZA-1")).andExpect(status().isForbidden());
        add(as(fx.travelerUid(), "TRAVELER", "SENDER"), bidId, order("ZA-1")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("forbidden"));
        add(stranger.uid(), bidId, order("ZA-1")).andExpect(status().isForbidden());

        assertThat(allOrders(bidId)).isZero();
        assertThat(firstOrderEvents()).isEmpty();
    }

    @Test
    @DisplayName("colis ordinaire ou offre inconnue : 404")
    void standardOrUnknownBidIs404() throws Exception {
        UUID standard = bidNegotiationService.propose(trip.getId(), sender.uid(),
                proposal("STRIPE", null, null), new MockHttpServletRequest()).bidId();
        jdbc.update("UPDATE bids SET status = 'ACCEPTED', awaiting_payment_expires_at = NULL WHERE id = ?", standard);

        add(sender.uid(), standard, order("ZA-1")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("shopping-parcel-not-found"));
        add(sender.uid(), UUID.randomUUID(), order("ZA-1")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("bid-not-found"));
    }

    @Test
    @DisplayName("eleventhOrderIsRejected : dix commandes au plus, 422 shopping-too-many-orders ; une supprimée libère une place")
    void eleventhOrderIsRejected() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        UUID first = null;
        for (int i = 1; i <= 10; i++) {
            UUID id = addOk(bidId, "ZA-" + i);
            if (i == 1) first = id;
        }

        add(sender.uid(), bidId, order("ZA-11")).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("shopping-too-many-orders"));
        assertThat(liveOrders(bidId)).isEqualTo(10);

        remove(sender.uid(), bidId, first).andExpect(status().isOk());
        add(sender.uid(), bidId, order("ZA-11")).andExpect(status().isCreated());
        assertThat(liveOrders(bidId)).isEqualTo(10);
    }

    @Test
    @DisplayName("nonHttpsTrackingUrlIsRejected : http, autre schéma, lien sans hôte, identifiants ou fragment, 422 shopping-invalid-tracking-url")
    void nonHttpsTrackingUrlIsRejected() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");

        // Le voyageur ouvre ce lien : un identifiant dans l'autorité maquille l'hôte affiché (hôte réel evil.example).
        for (String url : List.of("http://suivi.test/colis", "javascript:alert(1)", "ftp://suivi.test/x",
                "https://", "https:///chemin", "suivi.test/colis", "https://suivi.test/a b",
                "https://www.dhl.com@evil.example/suivi", "https://u:p@evil.example/", "https://suivi.test/colis#x",
                // Contre-oblique (lu comme « / » par le navigateur) et caractères de format invisibles.
                "https://\\/www.dhl.com@evil.example/", "https://\\evil.example/", "https://suivi.test/\u202Egpj.suivi",
                "https://www.dhl\u200B.com/suivi")) {
            Map<String, Object> body = order("ZA-1");
            body.put("trackingUrl", url);

            add(sender.uid(), bidId, body).andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.code").value("shopping-invalid-tracking-url"));
        }
        assertThat(allOrders(bidId)).isZero();
        assertThat(firstOrderEvents()).isEmpty();
    }

    @Test
    @DisplayName("foreignCaptureKeyIsRejected : clé sous le préfixe d'un autre, sous kyc/ ou avec « .. », 422 invalid-photo-key")
    void foreignCaptureKeyIsRejected() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        UUID other = UUID.randomUUID();

        for (String key : List.of("bids/" + other + "/capture.jpg", "kyc/" + sender.id() + "/selfie.jpg",
                "kyc/" + other + "/selfie.jpg", "tracking/" + bidId + "/1_pickup.jpg",
                "bids/" + sender.id() + "/../" + other + "/capture.jpg", "bids/" + sender.id() + "/",
                "bids/" + sender.id(), "/bids/" + sender.id() + "/capture.jpg")) {
            Map<String, Object> body = order("ZA-1");
            body.put("captureKey", key);

            add(sender.uid(), bidId, body).andExpect(status().isUnprocessableEntity())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("invalid-photo-key"));
        }
        assertThat(allOrders(bidId)).as("aucune clé étrangère n'est enregistrée").isZero();

        // La même vérification vaut à la modification : une commande valide ne peut pas recevoir une clé étrangère.
        UUID orderId = addOk(bidId, "ZA-OK");
        Map<String, Object> swap = order("ZA-OK");
        swap.put("captureKey", "kyc/" + other + "/selfie.jpg");
        replace(sender.uid(), bidId, orderId, swap).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("invalid-photo-key"));
        assertThat(jdbc.queryForObject("SELECT capture_key FROM shopping_orders WHERE id = ?", String.class, orderId))
                .isNull();
    }

    @Test
    @DisplayName("numéro trop long, montant nul ou trop précis, devise de 2 lettres : 422 de validation, rien d'écrit")
    void invalidBodyIs422() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        Map<String, Object> longNumber = order("Z".repeat(81));
        Map<String, Object> zero = order("ZA-1");
        zero.put("amount", BigDecimal.ZERO);
        Map<String, Object> tooPrecise = order("ZA-1");
        tooPrecise.put("amount", new BigDecimal("99999999999.99"));
        Map<String, Object> shortCurrency = order("ZA-1");
        shortCurrency.put("currency", "EU");

        add(sender.uid(), bidId, longNumber).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.violations.orderNumber").exists());
        add(sender.uid(), bidId, zero).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.violations.amount").exists());
        add(sender.uid(), bidId, tooPrecise).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.violations.amount").exists());
        add(sender.uid(), bidId, shortCurrency).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.violations.currency").exists());
        assertThat(allOrders(bidId)).isZero();
    }

    @Test
    @DisplayName("devise de 3 caractères mais pas 3 lettres une fois normalisée (« eu », « e1u ») : 422, rien d'écrit")
    void currencyMustBeThreeLettersAfterNormalisation() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        for (String currency : List.of("eu ", " eu", "e1u", "€UR")) {
            Map<String, Object> body = order("ZA-1");
            body.put("currency", currency);
            add(sender.uid(), bidId, body).andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.code").value("shopping-invalid-currency"))
                    .andExpect(jsonPath("$.violations.currency").exists());
        }
        assertThat(allOrders(bidId)).isZero();
    }

    // ── Commande sans numéro (lot 5) ─────────────────────────────────────────

    private static Map<String, Object> bareOrder() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", new BigDecimal("39.90"));
        body.put("currency", "EUR");
        return body;
    }

    @Test
    @DisplayName("sans numéro ni capture : enregistrée, numéro servi vide et jamais null, date d'enregistrement servie, voyageur prévenu")
    void orderWithoutNumberIsRecorded() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");

        String body = add(sender.uid(), bidId, bareOrder()).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        JsonNode saved = objectMapper.readTree(body).path("shopping").path("orders").get(0);
        // Une app d'avant le lot 5 lit ce champ comme un texte obligatoire : jamais absent, jamais null.
        assertThat(saved.path("orderNumber").isTextual()).isTrue();
        assertThat(saved.path("orderNumber").asText()).isEmpty();
        assertThat(Instant.parse(saved.path("orderedAt").asText()))
                .isCloseTo(Instant.now(), org.assertj.core.api.Assertions.within(1,
                        java.time.temporal.ChronoUnit.MINUTES));
        assertThat(jdbc.queryForObject("SELECT order_number FROM shopping_orders WHERE bid_id = ?", String.class,
                bidId)).isNull();
        assertThat(firstOrderEvents()).singleElement()
                .satisfies(event -> assertThat(event.bidId()).isEqualTo(bidId));
        JsonNode travelerSide = readBid(fx.travelerUid(), bidId, "TRAVELER").path("shopping").path("orders").get(0);
        assertThat(travelerSide.path("orderNumber").isTextual()).isTrue();
    }

    @Test
    @DisplayName("numéro ajouté plus tard : la même commande est corrigée, pas doublée, et sa date d'enregistrement ne bouge pas")
    void numberAddedLaterUpdatesTheSameOrder() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        JsonNode created = objectMapper.readTree(add(sender.uid(), bidId, bareOrder()).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).path("shopping").path("orders").get(0);
        Map<String, Object> withNumber = bareOrder();
        withNumber.put("orderNumber", "ZR48201937");

        JsonNode updated = objectMapper.readTree(replace(sender.uid(), bidId,
                UUID.fromString(created.path("id").asText()), withNumber).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).path("shopping").path("orders");

        assertThat(updated).hasSize(1);
        assertThat(updated.get(0).path("orderNumber").asText()).isEqualTo("ZR48201937");
        assertThat(Instant.parse(updated.get(0).path("orderedAt").asText()))
                .isCloseTo(Instant.parse(created.path("orderedAt").asText()),
                        org.assertj.core.api.Assertions.within(1, java.time.temporal.ChronoUnit.MILLIS));
        assertThat(liveOrders(bidId)).isEqualTo(1);
    }

    @Test
    @DisplayName("« C'est commandé » envoyé deux fois sans rien d'autre : une seule commande, un seul audit, voyageur prévenu une fois")
    void bareOrderSentTwiceIsRecordedOnce() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");

        add(sender.uid(), bidId, bareOrder()).andExpect(status().isCreated());
        add(sender.uid(), bidId, bareOrder()).andExpect(status().isCreated())
                .andExpect(jsonPath("$.shopping.orders.length()").value(1));

        assertThat(allOrders(bidId)).isEqualTo(1);
        assertThat(orderAudits(bidId)).hasSize(1);
        assertThat(firstOrderEvents()).hasSize(1);

        // Une seconde commande qui dit quelque chose de plus est bien une seconde commande.
        addOk(bidId, "ZA-2");
        assertThat(liveOrders(bidId)).isEqualTo(2);
    }

    @Test
    @DisplayName("achat dans une deuxième boutique, sans numéro lui non plus : autre montant ou autre devise, autre commande")
    void bareOrderOfAnotherShopIsRecorded() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        Map<String, Object> otherShop = bareOrder();
        otherShop.put("amount", new BigDecimal("12.50"));
        Map<String, Object> otherCurrency = bareOrder();
        otherCurrency.put("currency", "USD");

        add(sender.uid(), bidId, bareOrder()).andExpect(status().isCreated());
        add(sender.uid(), bidId, otherShop).andExpect(status().isCreated());
        add(sender.uid(), bidId, otherCurrency).andExpect(status().isCreated());
        Map<String, Object> sameAmountWrittenOtherwise = bareOrder();
        sameAmountWrittenOtherwise.put("amount", new BigDecimal("39.9"));
        add(sender.uid(), bidId, sameAmountWrittenOtherwise).andExpect(status().isCreated())
                .andExpect(jsonPath("$.shopping.orders.length()").value(3));

        assertThat(allOrders(bidId)).isEqualTo(3);
        assertThat(firstOrderEvents()).hasSize(1);
    }

    @Test
    @DisplayName("réponse perdue, même commande renvoyée avec sa capture : une seule commande ; dix minutes après, une autre")
    void sameOrderSentAgainIsRecordedOnce() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        Map<String, Object> withCapture = bareOrder();
        withCapture.put("orderNumber", "ZA-7");
        withCapture.put("captureKey", "bids/" + sender.id() + "/capture-1.jpg");
        // L'app renvoie la capture : elle a une nouvelle clé.
        Map<String, Object> sentAgain = new LinkedHashMap<>(withCapture);
        sentAgain.put("captureKey", "bids/" + sender.id() + "/capture-2.jpg");

        add(sender.uid(), bidId, withCapture).andExpect(status().isCreated());
        add(sender.uid(), bidId, sentAgain).andExpect(status().isCreated())
                .andExpect(jsonPath("$.shopping.orders.length()").value(1));

        assertThat(allOrders(bidId)).isEqualTo(1);
        assertThat(orderAudits(bidId)).hasSize(1);

        jdbc.update("UPDATE shopping_orders SET created_at = created_at - interval '11 minutes' WHERE bid_id = ?", bidId);
        add(sender.uid(), bidId, sentAgain).andExpect(status().isCreated())
                .andExpect(jsonPath("$.shopping.orders.length()").value(2));
    }

    @Test
    @DisplayName("capture ajoutée juste après « C'est commandé » : elle complète la commande au lieu d'en créer une")
    void captureSentRightAfterCompletesTheOrder() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        Map<String, Object> withCapture = bareOrder();
        withCapture.put("captureKey", "bids/" + sender.id() + "/capture-1.jpg");

        add(sender.uid(), bidId, bareOrder()).andExpect(status().isCreated());
        add(sender.uid(), bidId, withCapture).andExpect(status().isCreated())
                .andExpect(jsonPath("$.shopping.orders.length()").value(1));

        assertThat(jdbc.queryForObject("SELECT capture_key FROM shopping_orders WHERE bid_id = ?", String.class, bidId))
                .isEqualTo("bids/" + sender.id() + "/capture-1.jpg");
    }

    // ── Modification et suppression ──────────────────────────────────────────

    @Test
    @DisplayName("updateAndDeleteOrder : PUT remplace la commande, DELETE la retire en douceur, chaque route répond le colis")
    void updateAndDeleteOrder() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        UUID orderId = addOk(bidId, "ZA-100");
        UUID second = addOk(bidId, "ZA-200");

        Map<String, Object> changed = order("ZA-100B");
        changed.put("amount", new BigDecimal("55.00"));
        changed.put("currency", "usd");
        changed.put("trackingUrl", null);
        changed.put("captureKey", "bids/" + sender.id() + "/capture-2.jpg");
        replace(sender.uid(), bidId, orderId, changed).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(bidId.toString()))
                .andExpect(jsonPath("$.shopping.orders.length()").value(2))
                .andExpect(jsonPath("$.shopping.orders[0].orderNumber").value("ZA-100B"))
                .andExpect(jsonPath("$.shopping.orders[0].amount").value(55.00))
                .andExpect(jsonPath("$.shopping.orders[0].currency").value("USD"))
                .andExpect(jsonPath("$.shopping.orders[0].trackingUrl").doesNotExist())
                .andExpect(jsonPath("$.shopping.orders[0].captureUrl")
                        .value("https://r2.test/signed/bids/" + sender.id() + "/capture-2.jpg"))
                .andExpect(jsonPath("$.shopping.orders[1].orderNumber").value("ZA-200"));

        remove(sender.uid(), bidId, orderId).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(bidId.toString()))
                .andExpect(jsonPath("$.shopping.orders.length()").value(1))
                .andExpect(jsonPath("$.shopping.orders[0].id").value(second.toString()));

        assertThat(liveOrders(bidId)).isEqualTo(1);
        assertThat(allOrders(bidId)).as("suppression logique : la ligne reste").isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT deleted_at IS NOT NULL FROM shopping_orders WHERE id = ?",
                Boolean.class, orderId)).isTrue();
        assertThat(orderAudits(bidId)).as("l'audit n'est écrit qu'à la création").hasSize(2);

        // Une commande supprimée n'existe plus.
        remove(sender.uid(), bidId, orderId).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("shopping-order-not-found"));
        replace(sender.uid(), bidId, orderId, order("ZA-X")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("shopping-order-not-found"));
    }

    @Test
    @DisplayName("modifier ou supprimer la commande d'un autre colis, d'un autre expéditeur ou d'un colis verrouillé : refus")
    void updateAndDeleteAreScopedAndLocked() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        UUID orderId = addOk(bidId, "ZA-100");
        // Autre colis du même expéditeur : l'identifiant de commande ne s'y résout pas.
        UUID otherBid = shoppingBidOn(fx.planeTrip(10), sender, "ACCEPTED");
        ShoppingBidFixtures.Sender stranger = fx.sender();

        replace(sender.uid(), otherBid, orderId, order("ZA-9")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("shopping-order-not-found"));
        remove(sender.uid(), otherBid, orderId).andExpect(status().isNotFound());
        replace(stranger.uid(), bidId, orderId, order("ZA-9")).andExpect(status().isForbidden());
        remove(stranger.uid(), bidId, orderId).andExpect(status().isForbidden());
        mockMvc.perform(delete("/bids/{id}/shopping/orders/{orderId}", bidId, orderId)
                .with(as(fx.travelerUid(), "TRAVELER"))).andExpect(status().isForbidden());

        // Colis reçu : la commande ne bouge plus.
        jdbc.update("UPDATE shopping_parcels SET state = 'RECEIVED', received_at = now() WHERE bid_id = ?", bidId);
        replace(sender.uid(), bidId, orderId, order("ZA-9")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("shopping-orders-locked"));
        remove(sender.uid(), bidId, orderId).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("shopping-orders-locked"));

        assertThat(jdbc.queryForObject("SELECT order_number FROM shopping_orders WHERE id = ?", String.class,
                orderId)).isEqualTo("ZA-100");
        assertThat(liveOrders(bidId)).isEqualTo(1);
    }

    // ── Lecture ──────────────────────────────────────────────────────────────

    @Test
    @DisplayName("ordersAppearInBothParties'View : l'expéditeur et le voyageur lisent les commandes")
    void ordersAppearInBothPartiesView() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        Map<String, Object> body = order("ZA-100");
        body.put("captureKey", "bids/" + sender.id() + "/capture-1.jpg");
        add(sender.uid(), bidId, body).andExpect(status().isCreated());

        for (JsonNode bid : List.of(readBid(sender.uid(), bidId, "SENDER"),
                readBid(fx.travelerUid(), bidId, "TRAVELER"))) {
            JsonNode orders = bid.path("shopping").path("orders");
            assertThat(orders).hasSize(1);
            assertThat(orders.get(0).path("orderNumber").asText()).isEqualTo("ZA-100");
            assertThat(orders.get(0).path("amount").decimalValue()).isEqualByComparingTo("39.90");
            assertThat(orders.get(0).path("trackingUrl").asText()).isEqualTo("https://suivi.test/colis/ZA123");
            assertThat(orders.get(0).path("captureUrl").asText())
                    .isEqualTo("https://r2.test/signed/bids/" + sender.id() + "/capture-1.jpg");
        }
    }
}
