package com.yadony.api.shopping;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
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
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.yadony.api.shopping.ShoppingBidFixtures.firmOffer;
import static com.yadony.api.shopping.ShoppingBidFixtures.proposal;
import static com.yadony.api.shopping.ShoppingBidFixtures.shopping;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Ce que voit chaque partie d'un colis achat en ligne : l'adresse de réception chez le voyageur et le nom écrit sur le
 * colis ne parviennent à l'expéditeur qu'une fois le transport payé et le colis accepté ({@code ACCEPTED} à
 * {@code ARRIVED}), jamais avant ni après, et seulement à la lecture du colis (jamais dans une liste). Le téléphone du
 * voyageur n'y figure jamais : il ne sort que par {@code GET /bids/{id}/contact}. Sur PostgreSQL embarqué (toutes les migrations Flyway,
 * {@code ddl-auto=validate}), la lecture {@code GET /bids/{id}} tournant en transaction en lecture seule : la première
 * révélation doit tout de même être écrite et auditée, une seule fois.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
@TestPropertySource(properties = "yadony.shopping.enabled=true")
@DisplayName("Visibilité de l'adresse de réception d'un colis achat en ligne (Postgres)")
class ShoppingVisibilityIT {

    private static final String STREET = "12 rue des Lilas";
    private static final String PARCEL_NAME = "Fatou Sylla";
    private static final String TRAVELER_PHONE = "+221770009911";
    private static final String TRIP_PICKUP_LABEL = "Aéroport CDG";

    private static EmbeddedPostgres postgres;

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired BidService bidService;
    @Autowired BidNegotiationService bidNegotiationService;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate transactionTemplate;

    @MockitoBean StripeGateway stripeGateway;
    @MockitoBean FirebaseContactService firebaseContact;
    @MockitoBean StorageService storage;
    @MockitoSpyBean AuditService auditService;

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
     * Colis achat en ligne dont le voyageur a donné son adresse et son accord (fiche {@code CONSENTED}), puis placé
     * directement dans le statut voulu : seul ce qu'on lit à ce statut compte ici.
     */
    private UUID shoppingBid(String status) {
        // Un expéditeur et un trajet neufs à chaque colis : un expéditeur n'a qu'une demande en cours par trajet.
        trip = fx.planeTrip(10);
        sender = fx.sender();
        UUID bidId = bidNegotiationService.propose(trip.getId(), sender.uid(),
                proposal("STRIPE", shopping(7), new BigDecimal("40")), new MockHttpServletRequest()).bidId();
        jdbc.update("""
                UPDATE shopping_parcels
                SET state = 'CONSENTED', consent_at = now(), reception_label = 'Chez moi',
                    reception_street = ?, reception_extra = 'Bâtiment B, 3e étage', reception_postal_code = '75019',
                    reception_city = 'Paris', reception_country = 'FR', reception_recipient_name = ?
                WHERE bid_id = ?
                """, STREET, PARCEL_NAME, bidId);
        jdbc.update("UPDATE bids SET status = ?, awaiting_payment_expires_at = NULL WHERE id = ?", status, bidId);
        return bidId;
    }

    private String read(String uid, UUID bidId) throws Exception {
        return mockMvc.perform(get("/bids/{id}", bidId).with(as(uid)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private static void assertNoPersonalData(String body) {
        assertThat(body).doesNotContain(STREET).doesNotContain("Lilas").doesNotContain("75019")
                .doesNotContain(PARCEL_NAME).doesNotContain("Sylla").doesNotContain(TRAVELER_PHONE)
                .doesNotContain("Bâtiment B");
    }

    private Object revealedAt(UUID bidId) {
        return jdbc.queryForMap("SELECT address_revealed_at FROM shopping_parcels WHERE bid_id = ?", bidId)
                .get("address_revealed_at");
    }

    private List<String> revealAudits(UUID bidId) {
        return jdbc.queryForList("""
                SELECT COALESCE(payload::text, '') FROM audit_log
                WHERE entity_id = ? AND action = 'SHOPPING_ADDRESS_REVEALED'
                """, String.class, bidId);
    }

    // ── L'expéditeur, avant le paiement et après la fin ──────────────────────

    @Test
    @DisplayName("senderSeesNoAddressBeforePayment : ni rue, ni nom, ni téléphone, ni lieu de remise")
    void senderSeesNoAddressBeforePayment() throws Exception {
        for (String status : List.of("NEGOTIATING", "AWAITING_PAYMENT", "PAYMENT_ESCROWED")) {
            UUID bidId = shoppingBid(status);

            String body = read(sender.uid(), bidId);

            assertNoPersonalData(body);
            assertThat(body).as("lieu de remise du trajet, statut " + status).doesNotContain(TRIP_PICKUP_LABEL);
            JsonNode json = objectMapper.readTree(body);
            assertThat(json.path("handoverLocation").isMissingNode() || json.path("handoverLocation").isNull())
                    .as("handoverLocation, statut " + status).isTrue();
            assertThat(json.path("handoverAddress").isMissingNode() || json.path("handoverAddress").isNull())
                    .as("handoverAddress, statut " + status).isTrue();
            assertThat(json.path("parcelKind").asText()).isEqualTo("SHOPPING");
            assertThat(json.path("shopping").path("merchantName").asText()).isEqualTo("Zara");
            assertThat(json.path("shopping").path("consentGiven").asBoolean()).isTrue();
            assertThat(json.path("shopping").has("receptionAddress")).as("receptionAddress, statut " + status)
                    .isFalse();
            assertThat(revealedAt(bidId)).as("rien n'a été révélé, statut " + status).isNull();
            assertThat(revealAudits(bidId)).isEmpty();
        }
    }

    @Test
    @DisplayName("senderSeesAddressOnceAccepted : adresse complète, révélée et auditée une seule fois")
    void senderSeesAddressOnceAccepted() throws Exception {
        for (String status : List.of("ACCEPTED", "HANDED_OVER", "IN_TRANSIT", "ARRIVED")) {
            UUID bidId = shoppingBid(status);

            String first = read(sender.uid(), bidId);
            Object revealedAtFirstRead = revealedAt(bidId);
            String second = read(sender.uid(), bidId);

            for (String body : List.of(first, second)) {
                JsonNode address = objectMapper.readTree(body).path("shopping").path("receptionAddress");
                assertThat(address.path("label").asText()).as("statut " + status).isEqualTo("Chez moi");
                assertThat(address.path("street").asText()).isEqualTo(STREET);
                assertThat(address.path("extra").asText()).isEqualTo("Bâtiment B, 3e étage");
                assertThat(address.path("postalCode").asText()).isEqualTo("75019");
                assertThat(address.path("city").asText()).isEqualTo("Paris");
                assertThat(address.path("country").asText()).isEqualTo("FR");
                assertThat(address.path("recipientName").asText()).isEqualTo(PARCEL_NAME);
                // Le téléphone ne sort que par GET /bids/{id}/contact (audité, réglage « masquer mon numéro »).
                assertThat(address.has("phone")).as("pas de téléphone dans l'adresse").isFalse();
                assertThat(body).doesNotContain(TRAVELER_PHONE);
                // Le lieu de remise du trajet reste masqué : la remise se fait chez le voyageur.
                assertThat(body).doesNotContain(TRIP_PICKUP_LABEL);
            }
            assertThat(revealedAtFirstRead).as("posé à la première lecture, statut " + status).isNotNull();
            assertThat(revealedAt(bidId)).as("jamais réécrit").isEqualTo(revealedAtFirstRead);
            assertThat(revealAudits(bidId)).as("une seule entrée d'audit, statut " + status).singleElement()
                    .satisfies(payload -> assertThat(payload).doesNotContain("Lilas").doesNotContain("75019")
                            .doesNotContain("Paris").doesNotContain("Sylla").doesNotContain("Fatou")
                            .doesNotContain("+221").doesNotContain(STREET));
        }
    }

    @Test
    @DisplayName("la première révélation survit à la lecture seule, même sous lectures simultanées : un seul audit")
    void concurrentFirstReadsRevealOnce() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<String>> reads = List.of(
                    () -> read(sender.uid(), bidId), () -> read(sender.uid(), bidId),
                    () -> read(sender.uid(), bidId), () -> read(sender.uid(), bidId));
            for (Future<String> done : pool.invokeAll(reads)) {
                assertThat(done.get()).contains(STREET);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(revealedAt(bidId)).isNotNull();
        assertThat(revealAudits(bidId)).hasSize(1);
    }

    @Test
    @DisplayName("dans une transaction en écriture, la révélation rejoint celle de l'appelant (sans verrou en attente)")
    void revealJoinsAWritableTransaction() {
        UUID bidId = shoppingBid("ACCEPTED");

        String street = transactionTemplate.execute(tx ->
                bidService.getBidById(bidId, sender.uid()).shopping().receptionAddress().street());

        assertThat(street).isEqualTo(STREET);
        assertThat(revealedAt(bidId)).isNotNull();
        assertThat(revealAudits(bidId)).hasSize(1);
    }

    @Test
    @DisplayName("transaction en écriture annulée : ni horodatage ni audit ne subsistent, l'adresse sera révélée à la lecture suivante")
    void revealRollsBackWithAWritableTransaction() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");

        transactionTemplate.executeWithoutResult(tx -> {
            bidService.getBidById(bidId, sender.uid());
            tx.setRollbackOnly();
        });

        assertThat(revealedAt(bidId)).isNull();
        assertThat(revealAudits(bidId)).isEmpty();
        assertThat(read(sender.uid(), bidId)).contains(STREET);
        assertThat(revealAudits(bidId)).hasSize(1);
    }

    @Test
    @DisplayName("audit en échec à la première lecture : 200 sans adresse, rien d'horodaté, puis révélée à la lecture suivante")
    void failingRevealWriteServesNoAddress() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        doThrow(new IllegalStateException("audit_log indisponible")).when(auditService).log(
                eq("BID"), eq(bidId), eq("SHOPPING_ADDRESS_REVEALED"), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());

        String body = read(sender.uid(), bidId);

        assertNoPersonalData(body);
        assertThat(objectMapper.readTree(body).path("shopping").has("receptionAddress")).isFalse();
        assertThat(objectMapper.readTree(body).path("shopping").path("merchantName").asText()).isEqualTo("Zara");
        assertThat(revealedAt(bidId)).as("la mise à jour part avec la transaction annulée").isNull();
        assertThat(revealAudits(bidId)).isEmpty();

        org.mockito.Mockito.reset(auditService);
        assertThat(read(sender.uid(), bidId)).contains(STREET);
        assertThat(revealAudits(bidId)).hasSize(1);
    }

    @Test
    @DisplayName("senderLosesAddressAfterCancelOrCompletion : annulé, refusé ou livré, plus d'adresse")
    void senderLosesAddressAfterCancelOrCompletion() throws Exception {
        for (String status : List.of("CANCELLED", "PARCEL_REFUSED", "COMPLETED")) {
            UUID bidId = shoppingBid(status);

            String body = read(sender.uid(), bidId);

            assertNoPersonalData(body);
            assertThat(objectMapper.readTree(body).path("shopping").has("receptionAddress"))
                    .as("receptionAddress, statut " + status).isFalse();
            assertThat(revealedAt(bidId)).isNull();
            assertThat(revealAudits(bidId)).isEmpty();
        }
    }

    // ── Le voyageur ──────────────────────────────────────────────────────────

    @Test
    @DisplayName("travelerAlwaysSeesOwnAddress : son adresse dès l'accord, sans révélation ni audit")
    void travelerAlwaysSeesOwnAddress() throws Exception {
        for (String status : List.of("NEGOTIATING", "AWAITING_PAYMENT", "ACCEPTED", "ARRIVED", "COMPLETED",
                "CANCELLED")) {
            UUID bidId = shoppingBid(status);

            String body = read(fx.travelerUid(), bidId);

            JsonNode address = objectMapper.readTree(body).path("shopping").path("receptionAddress");
            assertThat(address.path("street").asText()).as("statut " + status).isEqualTo(STREET);
            assertThat(address.path("recipientName").asText()).isEqualTo(PARCEL_NAME);
            assertThat(address.path("city").asText()).isEqualTo("Paris");
            assertThat(revealedAt(bidId)).as("le voyageur ne déclenche aucune révélation").isNull();
            assertThat(revealAudits(bidId)).isEmpty();
        }
    }

    @Test
    @DisplayName("un colis sans accord de réception n'a pas d'adresse à servir, même au voyageur")
    void noConsentNoAddress() throws Exception {
        UUID bidId = bidNegotiationService.propose(trip.getId(), sender.uid(),
                proposal("STRIPE", shopping(7), new BigDecimal("40")), new MockHttpServletRequest()).bidId();

        JsonNode shopping = objectMapper.readTree(read(fx.travelerUid(), bidId)).path("shopping");

        assertThat(shopping.path("consentGiven").asBoolean()).isFalse();
        assertThat(shopping.has("receptionAddress")).isFalse();
    }

    // ── Commandes, réception, photos signées ─────────────────────────────────

    @Test
    @DisplayName("commandes et réception : servies aux deux parties, photos et capture en URL signée d'une heure")
    void ordersAndReceptionAreServedWithSignedUrls() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        jdbc.update("""
                INSERT INTO shopping_orders (id, bid_id, order_number, amount, currency, expected_delivery_date,
                                             tracking_url, capture_key, created_at, updated_at)
                VALUES (?, ?, 'ZA-4455', 39.90, 'EUR', CURRENT_DATE + 3, 'https://suivi.test/ZA-4455',
                        'bids/cap-1.jpg', now(), now())
                """, UUID.randomUUID(), bidId);
        jdbc.update("""
                UPDATE shopping_parcels
                SET state = 'RECEIVED', received_at = now(), received_weight_kg = 1.25,
                    received_photo_keys = 'tracking/x/a.jpg,tracking/x/b.jpg', received_conform = true
                WHERE bid_id = ?
                """, bidId);

        for (String uid : List.of(sender.uid(), fx.travelerUid())) {
            JsonNode view = objectMapper.readTree(read(uid, bidId)).path("shopping");

            assertThat(view.path("state").asText()).isEqualTo("RECEIVED");
            assertThat(view.path("orders")).hasSize(1);
            JsonNode order = view.path("orders").get(0);
            assertThat(order.path("orderNumber").asText()).isEqualTo("ZA-4455");
            assertThat(order.path("amount").decimalValue()).isEqualByComparingTo("39.90");
            assertThat(order.path("currency").asText()).isEqualTo("EUR");
            assertThat(order.path("trackingUrl").asText()).isEqualTo("https://suivi.test/ZA-4455");
            assertThat(order.path("captureUrl").asText()).isEqualTo("https://r2.test/signed/bids/cap-1.jpg");
            JsonNode reception = view.path("reception");
            assertThat(reception.path("weightKg").decimalValue()).isEqualByComparingTo("1.25");
            assertThat(reception.path("conform").asBoolean()).isTrue();
            assertThat(reception.path("photoUrls")).hasSize(2);
            assertThat(reception.path("photoUrls").get(0).asText()).isEqualTo("https://r2.test/signed/tracking/x/a.jpg");
        }
        verify(storage, org.mockito.Mockito.atLeastOnce())
                .generatePresignedUrl(eq("tracking/x/a.jpg"), eq(Duration.ofHours(1)));
    }

    // ── Colis ordinaire : rien ne change ─────────────────────────────────────

    @Test
    @DisplayName("standardBidKeepsHandoverAddress : lieu de remise du trajet, parcelKind STANDARD, pas de bloc shopping")
    void standardBidKeepsHandoverAddress() throws Exception {
        UUID bidId = bidService.createBid(trip.getId(), sender.uid(),
                firmOffer("STRIPE", null, new BigDecimal("40")), new MockHttpServletRequest()).id();

        for (String uid : List.of(sender.uid(), fx.travelerUid())) {
            JsonNode json = objectMapper.readTree(read(uid, bidId));

            assertThat(json.path("parcelKind").asText()).isEqualTo("STANDARD");
            assertThat(json.has("shopping")).isFalse();
            assertThat(json.path("handoverAddress").path("label").asText()).isEqualTo(TRIP_PICKUP_LABEL);
            assertThat(json.path("handoverAddress").path("lat").asDouble()).isEqualTo(49.009);
        }
    }

    @Test
    @DisplayName("aucune réponse ne porte le téléphone du voyageur, à aucun statut, pour aucune partie")
    void noTravelerPhoneInAnyBody() throws Exception {
        for (String status : List.of("NEGOTIATING", "PAYMENT_ESCROWED", "ACCEPTED", "HANDED_OVER", "IN_TRANSIT",
                "ARRIVED", "COMPLETED", "CANCELLED")) {
            UUID bidId = shoppingBid(status);

            for (String uid : List.of(sender.uid(), fx.travelerUid())) {
                String body = read(uid, bidId);
                // Le numéro du destinataire saisi par l'expéditeur reste servi comme avant : seul celui du voyageur
                // est banni.
                assertThat(body).as("statut " + status).doesNotContain(TRAVELER_PHONE);
                assertThat(objectMapper.readTree(body).path("shopping").path("receptionAddress").has("phone"))
                        .isFalse();
            }
            String mine = mockMvc.perform(get("/bids/me").with(as(sender.uid())))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
            assertThat(mine).doesNotContain(TRAVELER_PHONE);
        }
    }

    @Test
    @DisplayName("numéro choisi par le voyageur pour la livraison : servi avec l'adresse, aux mêmes moments, jamais dans un audit")
    void chosenDeliveryPhoneFollowsTheAddress() throws Exception {
        String chosen = "+33612345678";
        for (String status : List.of("NEGOTIATING", "AWAITING_PAYMENT", "PAYMENT_ESCROWED", "CANCELLED",
                "PARCEL_REFUSED", "COMPLETED")) {
            UUID bidId = shoppingBid(status);
            jdbc.update("UPDATE shopping_parcels SET reception_phone = ? WHERE bid_id = ?", chosen, bidId);
            assertThat(read(sender.uid(), bidId)).as("expéditeur, statut " + status).doesNotContain(chosen);
            assertThat(objectMapper.readTree(read(fx.travelerUid(), bidId)).path("shopping").path("receptionAddress")
                    .path("phone").asText()).as("voyageur, statut " + status).isEqualTo(chosen);
        }

        UUID accepted = shoppingBid("ACCEPTED");
        jdbc.update("UPDATE shopping_parcels SET reception_phone = ? WHERE bid_id = ?", chosen, accepted);
        String body = read(sender.uid(), accepted);
        assertThat(objectMapper.readTree(body).path("shopping").path("receptionAddress").path("phone").asText())
                .isEqualTo(chosen);
        assertThat(body).as("celui de son compte reste caché").doesNotContain(TRAVELER_PHONE);
        assertThat(revealAudits(accepted)).singleElement()
                .satisfies(payload -> assertThat(payload).doesNotContain("612345678"));
        assertThat(mockMvc.perform(get("/bids/me").with(as(sender.uid()))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString()).doesNotContain(chosen);
    }

    @Test
    @DisplayName("listes de l'expéditeur : jamais d'adresse ni de révélation ; l'ouverture du colis révèle et audite une fois")
    void listsNeverRevealTheAddress() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");

        String mine = mockMvc.perform(get("/bids/me").with(as(sender.uid())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(mine).contains(bidId.toString()).contains("Zara");
        assertNoPersonalData(mine);
        assertThat(revealedAt(bidId)).as("une liste ne révèle rien").isNull();
        assertThat(revealAudits(bidId)).isEmpty();

        String detail = read(sender.uid(), bidId);

        assertThat(objectMapper.readTree(detail).path("shopping").path("receptionAddress").path("street").asText())
                .isEqualTo(STREET);
        assertThat(revealedAt(bidId)).isNotNull();
        assertThat(revealAudits(bidId)).hasSize(1);

        // Relire la liste après la révélation ne sert toujours pas l'adresse, et n'audite rien de plus.
        String again = mockMvc.perform(get("/bids/me").with(as(sender.uid())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertNoPersonalData(again);
        assertThat(revealAudits(bidId)).hasSize(1);
    }

    @Test
    @DisplayName("carton orphelin : date et bouton « Je l'ai reçu » servis par le serveur, au seul voyageur du trajet")
    void strayFieldsFollowTheDeclarationRule() throws Exception {
        UUID cancelled = shoppingBid("CANCELLED");
        jdbc.update("UPDATE shopping_parcels SET address_revealed_at = now() WHERE bid_id = ?", cancelled);

        JsonNode forTraveler = objectMapper.readTree(read(fx.travelerUid(), cancelled)).path("shopping");
        JsonNode forSender = objectMapper.readTree(read(sender.uid(), cancelled)).path("shopping");
        assertThat(forTraveler.path("strayDeclarable").asBoolean()).as("voyageur, colis annulé, adresse montrée")
                .isTrue();
        assertThat(forTraveler.has("strayDeclarable")).isTrue();
        assertThat(forTraveler.has("strayArrivalAt")).isFalse();
        assertThat(forSender.path("strayDeclarable").asBoolean()).as("jamais pour l'expéditeur").isFalse();
        assertThat(forSender.has("strayDeclarable")).isTrue();

        jdbc.update("UPDATE shopping_parcels SET stray_arrival_at = now() WHERE bid_id = ?", cancelled);
        forTraveler = objectMapper.readTree(read(fx.travelerUid(), cancelled)).path("shopping");
        forSender = objectMapper.readTree(read(sender.uid(), cancelled)).path("shopping");
        assertThat(forTraveler.path("strayDeclarable").asBoolean()).as("déjà déclaré").isFalse();
        assertThat(forTraveler.path("strayArrivalAt").isMissingNode()).isFalse();
        assertThat(forSender.path("strayArrivalAt").isMissingNode()).as("l'expéditeur voit la date").isFalse();

        UUID accepted = shoppingBid("ACCEPTED");
        jdbc.update("UPDATE shopping_parcels SET address_revealed_at = now() WHERE bid_id = ?", accepted);
        assertThat(objectMapper.readTree(read(fx.travelerUid(), accepted)).path("shopping")
                .path("strayDeclarable").asBoolean()).as("colis encore en cours").isFalse();

        UUID neverShown = shoppingBid("CANCELLED");
        assertThat(objectMapper.readTree(read(fx.travelerUid(), neverShown)).path("shopping")
                .path("strayDeclarable").asBoolean()).as("adresse jamais montrée").isFalse();
    }

    @Test
    @DisplayName("les listes « mes colis » ne servent pas l'adresse avant le paiement ni le lieu de remise")
    void listsFollowTheSameRules() throws Exception {
        UUID bidId = shoppingBid("PAYMENT_ESCROWED");

        String mine = mockMvc.perform(get("/bids/me").with(as(sender.uid())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String forTrip = mockMvc.perform(get("/announcements/{id}/bids", trip.getId()).with(as(fx.travelerUid())))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertNoPersonalData(mine);
        assertThat(mine).contains(bidId.toString()).doesNotContain(TRIP_PICKUP_LABEL);
        assertThat(forTrip).contains(STREET);
    }

    // ── Le fil de négociation ────────────────────────────────────────────────

    @Test
    @DisplayName("negotiationResponseCarriesShoppingSummaryWithoutAddress : résumé du colis, aucune adresse")
    void negotiationResponseCarriesShoppingSummaryWithoutAddress() throws Exception {
        UUID bidId = shoppingBid("NEGOTIATING");

        for (String uid : List.of(sender.uid(), fx.travelerUid())) {
            String body = mockMvc.perform(get("/bids/{id}/negotiation", bidId).with(as(uid)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.parcelKind").value("SHOPPING"))
                    .andExpect(jsonPath("$.shoppingMerchantName").value("Zara"))
                    .andExpect(jsonPath("$.shoppingExpectedDeliveryDate").exists())
                    .andExpect(jsonPath("$.shoppingConsentGiven").value(true))
                    .andReturn().getResponse().getContentAsString();

            assertNoPersonalData(body);
            // « Boutique, valeur, date » dans la discussion de prix : la valeur telle que l'offre la stocke.
            JsonNode json = objectMapper.readTree(body);
            assertThat(json.path("shoppingParcelValue").decimalValue()).isEqualByComparingTo("40");
            assertThat(json.path("shoppingParcelValueCurrency").asText()).isEqualTo("EUR");
        }
    }

    @Test
    @DisplayName("un fil de colis ordinaire annonce STANDARD et rien d'achat en ligne")
    void standardNegotiationHasNoShoppingSummary() throws Exception {
        UUID bidId = bidNegotiationService.propose(trip.getId(), sender.uid(),
                proposal("STRIPE", null, new BigDecimal("40")), new MockHttpServletRequest()).bidId();

        mockMvc.perform(get("/bids/{id}/negotiation", bidId).with(as(sender.uid())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.parcelKind").value("STANDARD"))
                .andExpect(jsonPath("$.shoppingMerchantName").doesNotExist())
                .andExpect(jsonPath("$.shoppingParcelValue").doesNotExist())
                .andExpect(jsonPath("$.shoppingParcelValueCurrency").doesNotExist())
                .andExpect(jsonPath("$.shoppingConsentGiven").value(false));
    }
}
