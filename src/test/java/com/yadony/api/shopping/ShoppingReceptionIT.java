package com.yadony.api.shopping;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.cancellation.CancellationEntity;
import com.yadony.api.cancellation.CancellationReason;
import com.yadony.api.cancellation.CancellationRepository;
import com.yadony.api.cancellation.CancellationStatus;
import com.yadony.api.matching.BidNegotiationService;
import com.yadony.api.matching.events.ParcelRefusedEvent;
import com.yadony.api.payments.StripeGateway;
import com.yadony.api.shopping.events.ShoppingParcelReceivedEvent;
import com.yadony.api.shopping.events.ShoppingProblemReportedEvent;
import com.yadony.api.tracking.events.ParcelDepartedEvent;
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
import org.springframework.mock.web.MockMultipartFile;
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
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yadony.api.shopping.ShoppingBidFixtures.proposal;
import static com.yadony.api.shopping.ShoppingBidFixtures.shopping;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Réception du colis par le voyageur ({@code POST /bids/{id}/shopping/reception}) sur PostgreSQL embarqué : la
 * réception conforme remplace le scan DEPART (même étape, même code de retrait, mêmes événements), la réception non
 * conforme signale un problème sans toucher au colis, le refus d'un colis achat en ligne ne compte pas contre
 * l'expéditeur.
 */
@SpringBootTest
@ActiveProfiles("e2e")
@AutoConfigureMockMvc
@RecordApplicationEvents
@TestPropertySource(properties = "yadony.shopping.enabled=true")
@DisplayName("Réception d'un colis achat en ligne par le voyageur (Postgres)")
class ShoppingReceptionIT {

    private static final String TRAVELER_PHONE = "+221770009911";

    private static EmbeddedPostgres postgres;

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired BidNegotiationService bidNegotiationService;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired JdbcTemplate jdbc;
    @Autowired CancellationRepository cancellations;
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
        when(firebaseContact.getContact(anyString()))
                .thenReturn(new FirebaseContactService.Contact(TRAVELER_PHONE, null));
        when(storage.generatePresignedUrl(anyString(), any(Duration.class)))
                .thenAnswer(call -> "https://r2.test/signed/" + call.getArgument(0));
    }

    // ── Décor ────────────────────────────────────────────────────────────────

    private static RequestPostProcessor as(String uid, String... roles) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                Arrays.stream(roles).map(r -> new SimpleGrantedAuthority("ROLE_" + r)).toList()));
    }

    private RequestPostProcessor asTraveler() {
        return as(fx.travelerUid(), "TRAVELER");
    }

    /** Colis achat en ligne accordé par le voyageur (fiche {@code CONSENTED}) dans le statut voulu. */
    private UUID shoppingBid(String status) {
        // Un trajet et un expéditeur neufs à chaque colis : un expéditeur n'a qu'une demande en cours par trajet.
        trip = fx.planeTrip(10);
        sender = fx.sender();
        UUID bidId = bidNegotiationService.propose(trip.getId(), sender.uid(),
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

    private static String photo(UUID bidId, String name) {
        return "tracking/" + bidId + "/" + name + ".jpg";
    }

    private Map<String, Object> conform(UUID bidId, String weight) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("photoKeys", List.of(photo(bidId, "1700000000_DEPART"), photo(bidId, "1700000001_DEPART")));
        body.put("weightKg", new BigDecimal(weight));
        body.put("conform", true);
        return body;
    }

    private Map<String, Object> problem(UUID bidId, String reason) {
        Map<String, Object> body = conform(bidId, "2.5");
        body.put("conform", false);
        if (reason != null) {
            body.put("problemReason", reason);
        }
        body.put("problemComment", "Boîte écrasée");
        return body;
    }

    private ResultActions receive(RequestPostProcessor user, UUID bidId, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post("/bids/{id}/shopping/reception", bidId).with(user)
                .contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body)));
    }

    private ResultActions receive(UUID bidId, Map<String, Object> body) throws Exception {
        return receive(asTraveler(), bidId, body);
    }

    private long departSteps(UUID bidId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM tracking_events WHERE bid_id = ? AND event_type = 'DEPART'", Long.class, bidId);
    }

    private Map<String, Object> bidRow(UUID bidId) {
        return jdbc.queryForMap("SELECT status, confirmation_code FROM bids WHERE id = ?", bidId);
    }

    private Map<String, Object> parcelRow(UUID bidId) {
        return jdbc.queryForMap("""
                SELECT state, received_at, received_weight_kg, received_photo_keys, received_conform,
                       problem_reason, problem_comment, deferred_at
                FROM shopping_parcels WHERE bid_id = ?
                """, bidId);
    }

    private List<String> audits(UUID bidId, String action) {
        return jdbc.queryForList("SELECT COALESCE(payload::text, '') FROM audit_log WHERE entity_id = ? AND action = ?",
                String.class, bidId, action);
    }

    private List<ShoppingParcelReceivedEvent> receivedEvents(UUID bidId) {
        return events.stream(ShoppingParcelReceivedEvent.class).filter(e -> bidId.equals(e.bidId())).toList();
    }

    private List<ShoppingProblemReportedEvent> problemEvents(UUID bidId) {
        return events.stream(ShoppingProblemReportedEvent.class).filter(e -> bidId.equals(e.bidId())).toList();
    }

    // ── Réception conforme ───────────────────────────────────────────────────

    @Test
    @DisplayName("conformReceptionHandsOverAndGeneratesPickupCode : même effets qu'un scan DEPART")
    void conformReceptionHandsOverAndGeneratesPickupCode() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");

        receive(bidId, conform(bidId, "2.5"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.id").value(bidId.toString()))
                .andExpect(jsonPath("$.status").value("HANDED_OVER"))
                .andExpect(jsonPath("$.shopping.state").value("RECEIVED"))
                .andExpect(jsonPath("$.shopping.reception.conform").value(true))
                .andExpect(jsonPath("$.shopping.reception.weightKg").value(2.5))
                .andExpect(jsonPath("$.shopping.reception.photoUrls.length()").value(2));

        assertThat(bidRow(bidId).get("status")).isEqualTo("HANDED_OVER");
        assertThat(bidRow(bidId).get("confirmation_code")).isNotNull();
        assertThat(departSteps(bidId)).isEqualTo(1);
        Map<String, Object> step = jdbc.queryForMap(
                "SELECT scan_method, photo_url FROM tracking_events WHERE bid_id = ? AND event_type = 'DEPART'", bidId);
        assertThat(step.get("scan_method")).isEqualTo("SHOPPING_RECEPTION");
        assertThat(step.get("photo_url")).isEqualTo(photo(bidId, "1700000000_DEPART"));

        Map<String, Object> parcel = parcelRow(bidId);
        assertThat(parcel.get("state")).isEqualTo("RECEIVED");
        assertThat(parcel.get("received_at")).isNotNull();
        assertThat((BigDecimal) parcel.get("received_weight_kg")).isEqualByComparingTo("2.5");
        assertThat(parcel.get("received_photo_keys"))
                .isEqualTo(photo(bidId, "1700000000_DEPART") + "," + photo(bidId, "1700000001_DEPART"));
        assertThat(parcel.get("received_conform")).isEqualTo(true);
        assertThat(parcel.get("problem_reason")).isNull();

        assertThat(receivedEvents(bidId)).singleElement().satisfies(event -> {
            assertThat(event.senderId()).isEqualTo(sender.id());
            assertThat(event.travelerId()).isEqualTo(fx.travelerId);
            assertThat(event.weightKg()).isEqualByComparingTo("2.5");
            assertThat(event.agreedWeightKg()).isEqualByComparingTo("5");
        });
        assertThat(events.stream(ParcelDepartedEvent.class).filter(e -> bidId.equals(e.bidId()))).hasSize(1);
        assertThat(audits(bidId, "SHOPPING_RECEIVED")).singleElement().satisfies(payload -> assertThat(payload)
                .doesNotContain("Lilas").doesNotContain("Sylla").doesNotContain("Awa").doesNotContain("+221"));
        assertThat(audits(bidId, "CODE_GENERATED")).hasSize(1);
    }

    @Test
    @DisplayName("secondReceptionIs409AndCreatesNothing : 409 shopping-already-received, une seule étape DEPART")
    void secondReceptionIs409AndCreatesNothing() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        receive(bidId, conform(bidId, "2.5")).andExpect(status().isOk());

        receive(bidId, conform(bidId, "3")).andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("shopping-already-received"));

        assertThat(departSteps(bidId)).isEqualTo(1);
        assertThat((BigDecimal) parcelRow(bidId).get("received_weight_kg")).isEqualByComparingTo("2.5");
        assertThat(receivedEvents(bidId)).hasSize(1);
        assertThat(audits(bidId, "SHOPPING_RECEIVED")).hasSize(1);
    }

    @Test
    @DisplayName("étape DEPART déjà présente (autre chemin) : 409 shopping-already-received, jamais un 500")
    void existingDepartStepIs409NotA500() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        jdbc.update("INSERT INTO tracking_events (id, bid_id, event_type, scanned_at) VALUES (?, ?, 'DEPART', now())",
                UUID.randomUUID(), bidId);

        receive(bidId, conform(bidId, "2.5")).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("shopping-already-received"));

        assertThat(departSteps(bidId)).isEqualTo(1);
        assertThat(parcelRow(bidId).get("state")).isEqualTo("CONSENTED");
        assertThat(bidRow(bidId).get("status")).isEqualTo("ACCEPTED");
    }

    @Test
    @DisplayName("receptionWithoutPhotoIsRejected : sans photo, plus de quatre photos, poids nul ou conformité absente : 422")
    void receptionWithoutPhotoIsRejected() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        Map<String, Object> noPhoto = conform(bidId, "2.5");
        noPhoto.put("photoKeys", List.of());
        Map<String, Object> missingPhotos = conform(bidId, "2.5");
        missingPhotos.remove("photoKeys");
        Map<String, Object> tooMany = conform(bidId, "2.5");
        tooMany.put("photoKeys", List.of(photo(bidId, "1"), photo(bidId, "2"), photo(bidId, "3"), photo(bidId, "4"),
                photo(bidId, "5")));
        Map<String, Object> tooLight = conform(bidId, "0.05");
        Map<String, Object> noConform = conform(bidId, "2.5");
        noConform.remove("conform");
        Map<String, Object> noWeight = conform(bidId, "2.5");
        noWeight.remove("weightKg");

        for (Map<String, Object> body : List.of(noPhoto, missingPhotos, tooMany, tooLight, noConform, noWeight)) {
            receive(bidId, body).andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.violations").exists());
        }

        assertThat(departSteps(bidId)).isZero();
        assertThat(parcelRow(bidId).get("state")).isEqualTo("CONSENTED");
        assertThat(receivedEvents(bidId)).isEmpty();
    }

    @Test
    @DisplayName("photoKeyOfAnotherBidIsRejected : clé d'un autre colis, KYC, remontée de chemin, virgule : 422, rien d'écrit")
    void photoKeyOfAnotherBidIsRejected() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        UUID other = UUID.randomUUID();
        List<String> foreign = List.of(
                photo(other, "1700000000_DEPART"),
                "kyc/" + fx.travelerId + "/1700000000_selfie.jpg",
                "bids/" + sender.id() + "/photo.jpg",
                "tracking/" + bidId + "/../" + other + "/1.jpg",
                "tracking/" + bidId + "/a.jpg,kyc/" + fx.travelerId + "/b.jpg",
                "https://evil.test/tracking/" + bidId + "/1.jpg",
                "tracking/" + bidId + "/");

        for (String key : foreign) {
            Map<String, Object> body = conform(bidId, "2.5");
            body.put("photoKeys", List.of(photo(bidId, "ok"), key));
            receive(bidId, body).andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.code").value("invalid-photo-url"));
        }

        assertThat(departSteps(bidId)).isZero();
        assertThat(parcelRow(bidId).get("state")).isEqualTo("CONSENTED");
        assertThat(parcelRow(bidId).get("received_photo_keys")).isNull();
    }

    @Test
    @DisplayName("senderCannotConfirmReception : l'expéditeur, un autre voyageur : 403, rien d'écrit")
    void senderCannotConfirmReception() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        ShoppingBidFixtures fxOther = new ShoppingBidFixtures(jdbc, announcementRepository);

        // Rôle expéditeur seul : refusé par le rôle ; expéditeur qui cumule le rôle voyageur : refusé par le service.
        receive(as(sender.uid(), "SENDER"), bidId, conform(bidId, "2.5")).andExpect(status().isForbidden());
        receive(as(sender.uid(), "TRAVELER", "SENDER"), bidId, conform(bidId, "2.5")).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("forbidden"));
        receive(as(fxOther.travelerUid(), "TRAVELER"), bidId, conform(bidId, "2.5")).andExpect(status().isForbidden());

        assertThat(departSteps(bidId)).isZero();
        assertThat(parcelRow(bidId).get("state")).isEqualTo("CONSENTED");
        assertThat(receivedEvents(bidId)).isEmpty();
    }

    @Test
    @DisplayName("receptionBeforePaymentIs409 : avant l'acceptation ou après la fin, 409 shopping-reception-not-allowed")
    void receptionBeforePaymentIs409() throws Exception {
        for (String status : List.of("NEGOTIATING", "PENDING", "AWAITING_PAYMENT", "PAYMENT_ESCROWED", "COMPLETED",
                "CANCELLED")) {
            UUID bidId = shoppingBid(status);

            receive(bidId, conform(bidId, "2.5")).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("shopping-reception-not-allowed"));

            assertThat(departSteps(bidId)).as("rien d'écrit, statut " + status).isZero();
            assertThat(parcelRow(bidId).get("received_at")).isNull();
        }
    }

    @Test
    @DisplayName("colis ordinaire ou offre inconnue : 404")
    void standardOrUnknownBidIs404() throws Exception {
        UUID standard = bidNegotiationService.propose(fx.planeTrip(10).getId(), fx.sender().uid(),
                proposal("STRIPE", null, null), new MockHttpServletRequest()).bidId();
        jdbc.update("UPDATE bids SET status = 'ACCEPTED' WHERE id = ?", standard);

        receive(standard, conform(standard, "2.5")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("shopping-parcel-not-found"));
        receive(UUID.randomUUID(), conform(standard, "2.5")).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("bid-not-found"));

        assertThat(departSteps(standard)).isZero();
    }

    @Test
    @DisplayName("heavierThanAgreedStillHandsOver : 3 kg pour 1 kg convenu, remise faite, événement avec les deux poids")
    void heavierThanAgreedStillHandsOver() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        jdbc.update("UPDATE bids SET weight_kg = 1.00 WHERE id = ?", bidId);

        receive(bidId, conform(bidId, "3")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("HANDED_OVER"));

        assertThat(bidRow(bidId).get("status")).isEqualTo("HANDED_OVER");
        assertThat(receivedEvents(bidId)).singleElement().satisfies(event -> {
            assertThat(event.weightKg()).isEqualByComparingTo("3");
            assertThat(event.agreedWeightKg()).isEqualByComparingTo("1");
        });
    }

    @Test
    @DisplayName("colis reporté ou trajet parti : réception enregistrée (RECEIVED_DEFERRED), le colis ne bouge pas")
    void deferredOrDepartedTripRecordsReceptionWithoutHandover() throws Exception {
        UUID deferred = shoppingBid("ACCEPTED");
        jdbc.update("UPDATE shopping_parcels SET state = 'DEFERRED', deferred_at = now() WHERE bid_id = ?", deferred);
        UUID departed = shoppingBid("ACCEPTED");
        jdbc.update("UPDATE announcements SET departure_date = current_date - 2 WHERE id = ?", trip.getId());

        for (UUID bidId : List.of(deferred, departed)) {
            receive(bidId, conform(bidId, "2.5")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("ACCEPTED"))
                    .andExpect(jsonPath("$.shopping.state").value("RECEIVED_DEFERRED"));

            assertThat(bidRow(bidId).get("status")).isEqualTo("ACCEPTED");
            assertThat(bidRow(bidId).get("confirmation_code")).isNull();
            assertThat(departSteps(bidId)).isZero();
            assertThat(parcelRow(bidId).get("state")).isEqualTo("RECEIVED_DEFERRED");
            assertThat(parcelRow(bidId).get("deferred_at")).as("le report est acté").isNotNull();
            assertThat(parcelRow(bidId).get("received_conform")).isEqualTo(true);
            assertThat(receivedEvents(bidId)).hasSize(1);
            assertThat(audits(bidId, "SHOPPING_RECEIVED")).hasSize(1);

            // Un second appel ne recrée rien.
            receive(bidId, conform(bidId, "2.5")).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("shopping-already-received"));
            assertThat(receivedEvents(bidId)).hasSize(1);
        }
    }

    // ── Trajet en cours, report acté, absence de l'expéditeur, intégrité ─────

    /** Réception conforme mise de côté : achat resté chez le voyageur, report acté, aucune remise ni code. */
    private void assertReceivedButNotHandedOver(UUID bidId) {
        assertThat(bidRow(bidId).get("status")).isEqualTo("ACCEPTED");
        assertThat(bidRow(bidId).get("confirmation_code")).isNull();
        assertThat(departSteps(bidId)).isZero();
        assertThat(parcelRow(bidId).get("state")).isEqualTo("RECEIVED_DEFERRED");
        assertThat(parcelRow(bidId).get("deferred_at")).isNotNull();
        assertThat(receivedEvents(bidId)).hasSize(1);
        assertThat(events.stream(ParcelDepartedEvent.class).filter(e -> bidId.equals(e.bidId()))).isEmpty();
    }

    @Test
    @DisplayName("trajet IN_PROGRESS avant son heure de départ (autre colis scanné en TRANSIT) : reçu sans remise")
    void inProgressTripBeforeDepartureRecordsReceptionWithoutHandover() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        jdbc.update("UPDATE announcements SET status = 'IN_PROGRESS' WHERE id = ?", trip.getId());

        receive(bidId, conform(bidId, "2.5")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.shopping.state").value("RECEIVED_DEFERRED"));

        assertReceivedButNotHandedOver(bidId);
    }

    @Test
    @DisplayName("trajet sans heure, le jour du départ, IN_PROGRESS : hasDeparted est faux mais le colis n'est pas remis")
    void inProgressTripWithoutTimeOnDepartureDayRecordsReceptionWithoutHandover() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        jdbc.update("UPDATE announcements SET status = 'IN_PROGRESS', departure_date = ?, departure_time = NULL, "
                + "departure_at = NULL WHERE id = ?", LocalDate.now(), trip.getId());

        receive(bidId, conform(bidId, "2.5")).andExpect(status().isOk())
                .andExpect(jsonPath("$.shopping.state").value("RECEIVED_DEFERRED"));

        assertReceivedButNotHandedOver(bidId);
    }

    @Test
    @DisplayName("colis reporté, puis problème signalé : le report est conservé, la réception conforme suivante ne remet pas")
    void deferralSurvivesAProblemReport() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        jdbc.update("UPDATE shopping_parcels SET state = 'DEFERRED', deferred_at = now() WHERE bid_id = ?", bidId);

        receive(bidId, problem(bidId, "DAMAGED")).andExpect(status().isOk());
        assertThat(parcelRow(bidId).get("state")).isEqualTo("PROBLEM");
        assertThat(parcelRow(bidId).get("deferred_at")).as("le report n'est pas perdu par le problème").isNotNull();

        receive(bidId, conform(bidId, "2.5")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.shopping.state").value("RECEIVED_DEFERRED"));

        assertReceivedButNotHandedOver(bidId);
        assertThat(parcelRow(bidId).get("problem_reason")).isNull();
    }

    @Test
    @DisplayName("trajet ACTIVE ou FULL pas parti, jamais reporté : remise normale (non-régression)")
    void activeOrFullTripNotDepartedHandsOver() throws Exception {
        for (String tripStatus : List.of("ACTIVE", "FULL")) {
            UUID bidId = shoppingBid("ACCEPTED");
            jdbc.update("UPDATE announcements SET status = ? WHERE id = ?", tripStatus, trip.getId());

            receive(bidId, conform(bidId, "2.5")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("HANDED_OVER"));

            assertThat(departSteps(bidId)).as(tripStatus).isEqualTo(1);
            assertThat(parcelRow(bidId).get("state")).isEqualTo("RECEIVED");
            assertThat(parcelRow(bidId).get("deferred_at")).isNull();
        }
    }

    private CancellationEntity senderNoShow(UUID bidId, CancellationStatus noShowStatus) {
        CancellationEntity c = new CancellationEntity();
        c.setBidId(bidId);
        c.setCancelledBy(fx.travelerId);
        c.setReason(CancellationReason.SENDER_NO_SHOW.name());
        c.setNoShowStatus(noShowStatus);
        c.setContestationDeadline(OffsetDateTime.now().plusHours(24));
        return cancellations.saveAndFlush(c);
    }

    /**
     * Décision : la réception remplace le scan DEPART et passe par les mêmes gardes. Une absence de l'expéditeur
     * contestée ou confirmée bloque donc la réception conforme (409), comme un scan ; une absence encore en attente
     * est levée par la remise.
     */
    @Test
    @DisplayName("absence de l'expéditeur contestée ou confirmée : la réception conforme est refusée en 409, comme un scan DEPART")
    void contestedOrConfirmedSenderAbsenceBlocksReception() throws Exception {
        for (CancellationStatus blocking : List.of(CancellationStatus.CONTESTED, CancellationStatus.CONFIRMED)) {
            UUID bidId = shoppingBid("ACCEPTED");
            senderNoShow(bidId, blocking);

            receive(bidId, conform(bidId, "2.5")).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("handover-sender-noshow-pending"));

            assertThat(departSteps(bidId)).as(blocking.name()).isZero();
            assertThat(bidRow(bidId).get("status")).isEqualTo("ACCEPTED");
            assertThat(parcelRow(bidId).get("state")).isEqualTo("CONSENTED");
            assertThat(parcelRow(bidId).get("received_at")).isNull();
            assertThat(receivedEvents(bidId)).isEmpty();
        }
    }

    @Test
    @DisplayName("absence de l'expéditeur en attente : la remise passe et lève la déclaration")
    void pendingSenderAbsenceIsWithdrawnByReception() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        CancellationEntity c = senderNoShow(bidId, CancellationStatus.PENDING_CONFIRMATION);

        receive(bidId, conform(bidId, "2.5")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("HANDED_OVER"));

        assertThat(cancellations.findById(c.getId()).orElseThrow().getNoShowStatus())
                .isEqualTo(CancellationStatus.RESOLVED);
    }

    @Test
    @DisplayName("clé de 600 caractères sous le bon préfixe : 422 (pas 409), rien d'écrit")
    void tooLongPhotoKeyIs422() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        String prefix = "tracking/" + bidId + "/";
        Map<String, Object> body = conform(bidId, "2.5");
        body.put("photoKeys", List.of(prefix + "a".repeat(600 - prefix.length())));

        receive(bidId, body).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.violations").exists());

        assertThat(departSteps(bidId)).isZero();
        assertThat(parcelRow(bidId).get("state")).isEqualTo("CONSENTED");
        assertThat(parcelRow(bidId).get("received_at")).isNull();
        assertThat(receivedEvents(bidId)).isEmpty();
    }

    // ── Problème ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("problemKeepsBidAcceptedAndNotifiesSender : état PROBLEM, colis ACCEPTED, événement vers l'expéditeur")
    void problemKeepsBidAcceptedAndNotifiesSender() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");

        receive(bidId, problem(bidId, "DAMAGED")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.shopping.state").value("PROBLEM"))
                .andExpect(jsonPath("$.shopping.reception.conform").value(false))
                .andExpect(jsonPath("$.shopping.reception.problemReason").value("DAMAGED"))
                .andExpect(jsonPath("$.shopping.reception.problemComment").value("Boîte écrasée"));

        assertThat(bidRow(bidId).get("status")).isEqualTo("ACCEPTED");
        assertThat(bidRow(bidId).get("confirmation_code")).isNull();
        assertThat(departSteps(bidId)).isZero();
        Map<String, Object> parcel = parcelRow(bidId);
        assertThat(parcel.get("state")).isEqualTo("PROBLEM");
        assertThat(parcel.get("received_conform")).isEqualTo(false);
        assertThat(parcel.get("problem_reason")).isEqualTo("DAMAGED");
        assertThat(parcel.get("problem_comment")).isEqualTo("Boîte écrasée");
        assertThat(problemEvents(bidId)).singleElement().satisfies(event -> {
            assertThat(event.senderId()).isEqualTo(sender.id());
            assertThat(event.travelerId()).isEqualTo(fx.travelerId);
            assertThat(event.reason()).isEqualTo("DAMAGED");
        });
        assertThat(receivedEvents(bidId)).isEmpty();
        assertThat(audits(bidId, "SHOPPING_PROBLEM_REPORTED")).singleElement().satisfies(payload -> assertThat(payload)
                .contains("DAMAGED").doesNotContain("Boîte écrasée").doesNotContain("Lilas"));
    }

    @Test
    @DisplayName("problemWithoutReasonIs422 : motif absent ou inconnu, 422 shopping-problem-reason-required, rien d'écrit")
    void problemWithoutReasonIs422() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");

        receive(bidId, problem(bidId, null)).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("shopping-problem-reason-required"));
        receive(bidId, problem(bidId, "BOGUS")).andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("shopping-problem-reason-required"));
        receive(bidId, problem(bidId, "  ")).andExpect(status().isUnprocessableEntity());

        assertThat(parcelRow(bidId).get("state")).isEqualTo("CONSENTED");
        assertThat(parcelRow(bidId).get("received_at")).isNull();
        assertThat(problemEvents(bidId)).isEmpty();
    }

    @Test
    @DisplayName("commentaire de plus de 500 caractères : 422")
    void tooLongProblemCommentIs422() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        Map<String, Object> body = problem(bidId, "OTHER");
        body.put("problemComment", "x".repeat(501));

        receive(bidId, body).andExpect(status().isUnprocessableEntity());
    }

    @Test
    @DisplayName("conformAfterProblemHandsOver : un nouvel appel conforme remet le colis et efface le problème")
    void conformAfterProblemHandsOver() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        receive(bidId, problem(bidId, "MISSING_OR_DIFFERENT")).andExpect(status().isOk());
        // Un second signalement est aussi permis.
        receive(bidId, problem(bidId, "OTHER")).andExpect(status().isOk());
        assertThat(parcelRow(bidId).get("problem_reason")).isEqualTo("OTHER");

        receive(bidId, conform(bidId, "2.5")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("HANDED_OVER"))
                .andExpect(jsonPath("$.shopping.state").value("RECEIVED"))
                .andExpect(jsonPath("$.shopping.reception.conform").value(true))
                .andExpect(jsonPath("$.shopping.reception.problemReason").doesNotExist());

        assertThat(departSteps(bidId)).isEqualTo(1);
        Map<String, Object> parcel = parcelRow(bidId);
        assertThat(parcel.get("state")).isEqualTo("RECEIVED");
        assertThat(parcel.get("problem_reason")).isNull();
        assertThat(parcel.get("problem_comment")).isNull();
        assertThat(receivedEvents(bidId)).hasSize(1);
        assertThat(problemEvents(bidId)).hasSize(2);
    }

    private Map<String, Object> withPhotos(Map<String, Object> body, UUID bidId, String... names) {
        body.put("photoKeys", java.util.Arrays.stream(names).map(name -> photo(bidId, name)).toList());
        return body;
    }

    @Test
    @DisplayName("les photos d'un problème signalé restent après la réception conforme : ajoutées, sans doublon, l'envoi courant en dernier")
    void problemPhotosAreKeptAfterAConformReception() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        receive(bidId, withPhotos(problem(bidId, "DAMAGED"), bidId, "p1", "p2")).andExpect(status().isOk());

        receive(bidId, withPhotos(conform(bidId, "2.5"), bidId, "c1", "p2")).andExpect(status().isOk())
                .andExpect(jsonPath("$.shopping.reception.photoUrls.length()").value(3))
                .andExpect(jsonPath("$.shopping.reception.photoUrls[0]")
                        .value("https://r2.test/signed/" + photo(bidId, "p1")));

        // p2, renvoyée avec la réception conforme, prend sa place dans cet envoi (D9) : la coupe aux 8 plus récentes
        // ne peut jamais la faire tomber.
        assertThat(parcelRow(bidId).get("received_photo_keys"))
                .isEqualTo(photo(bidId, "p1") + "," + photo(bidId, "c1") + "," + photo(bidId, "p2"));
        // La remise garde pour preuve la première photo de la réception conforme.
        assertThat(jdbc.queryForObject("SELECT photo_url FROM tracking_events WHERE bid_id = ? AND event_type = 'DEPART'",
                String.class, bidId)).isEqualTo(photo(bidId, "c1"));
    }

    @Test
    @DisplayName("au plus huit photos gardées : les plus récentes, la réception conforme toujours complète")
    void storedPhotoListIsCappedAtEightKeepingTheLatest() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        receive(bidId, withPhotos(problem(bidId, "DAMAGED"), bidId, "a1", "a2", "a3", "a4"))
                .andExpect(status().isOk());
        receive(bidId, withPhotos(problem(bidId, "OTHER"), bidId, "b1", "b2", "b3", "b4"))
                .andExpect(status().isOk());

        receive(bidId, withPhotos(conform(bidId, "2.5"), bidId, "c1", "c2")).andExpect(status().isOk());

        assertThat(String.valueOf(parcelRow(bidId).get("received_photo_keys")).split(",")).containsExactly(
                photo(bidId, "a3"), photo(bidId, "a4"), photo(bidId, "b1"), photo(bidId, "b2"), photo(bidId, "b3"),
                photo(bidId, "b4"), photo(bidId, "c1"), photo(bidId, "c2"));
    }

    // ── L'équipe est prévenue ────────────────────────────────────────────────

    private void awaitOpenProblemAlerts(UUID bidId, long expected) {
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("SELECT count(*) FROM admin_alerts WHERE type = ? AND resolved = false",
                        Long.class, "SHOPPING_PROBLEM_" + bidId)).isEqualTo(expected));
    }

    @Test
    @DisplayName("problème signalé : une seule alerte pour l'équipe, sans rien de personnel, fermée par la réception conforme")
    void teamIsWarnedOfAProblemUntilItIsSolved() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");

        receive(bidId, problem(bidId, "DAMAGED")).andExpect(status().isOk());
        awaitOpenProblemAlerts(bidId, 1);
        receive(bidId, problem(bidId, "OTHER")).andExpect(status().isOk());
        awaitOpenProblemAlerts(bidId, 1);
        Map<String, Object> alert = jdbc.queryForMap("SELECT severity, detail, payload::text AS payload FROM admin_alerts "
                + "WHERE type = ?", "SHOPPING_PROBLEM_" + bidId);
        assertThat(alert.get("severity")).isEqualTo("WARN");
        assertThat(String.valueOf(alert)).doesNotContain("Lilas").doesNotContain("Sylla").doesNotContain("Boîte")
                .doesNotContain("+221");

        receive(bidId, conform(bidId, "2.5")).andExpect(status().isOk());
        awaitOpenProblemAlerts(bidId, 0);
    }

    // ── Refus du colis ───────────────────────────────────────────────────────

    private int refusedCount(UUID userId) {
        return jdbc.queryForObject("SELECT refused_count FROM users WHERE id = ?", Integer.class, userId);
    }

    private ResultActions refuse(UUID bidId) throws Exception {
        return mockMvc.perform(post("/bids/{id}/refuse-parcel", bidId).with(asTraveler())
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Contenu interdit\"}"));
    }

    @Test
    @DisplayName("colis en espèces refusé après un problème : les frais de service avancés sont rendus au voyageur, une fois")
    void refusedCashPurchaseGivesTheServiceFeeBack() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        jdbc.update("UPDATE bids SET payment_method = 'CASH', commission_status = 'CHARGED', "
                + "commission_charged_via = 'WALLET' WHERE id = ?", bidId);
        jdbc.update("INSERT INTO wallet_transactions (id, user_id, bid_id, currency, type, amount, balance_after, created_at) "
                + "VALUES (?, ?, ?, 'EUR', 'COMMISSION_DEDUCTED', -2.80, 0, now())", UUID.randomUUID(), fx.travelerId, bidId);
        receive(bidId, problem(bidId, "MISSING_OR_DIFFERENT")).andExpect(status().isOk());
        awaitOpenProblemAlerts(bidId, 1);

        refuse(bidId).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PARCEL_REFUSED"));

        // L'alerte « carton à rendre » prend le relais : une seule reste ouverte pour l'équipe.
        awaitOpenProblemAlerts(bidId, 0);
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("SELECT commission_status FROM bids WHERE id = ?", String.class, bidId))
                        .isEqualTo("REFUNDED"));
        assertThat(jdbc.queryForList("SELECT amount FROM wallet_transactions WHERE bid_id = ? AND type = 'REFUND'",
                BigDecimal.class, bidId)).singleElement()
                .satisfies(amount -> assertThat(amount).isEqualByComparingTo("2.80"));
    }

    @Test
    @DisplayName("refusingShoppingParcelDoesNotCountAgainstSender : colis refusé, refused_count de l'expéditeur inchangé")
    void refusingShoppingParcelDoesNotCountAgainstSender() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        // Le refus d'un achat en ligne suit un problème signalé à la réception.
        receive(bidId, problem(bidId, "FORBIDDEN_CONTENT")).andExpect(status().isOk());
        int before = refusedCount(sender.id());

        refuse(bidId).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PARCEL_REFUSED"));

        assertThat(bidRow(bidId).get("status")).isEqualTo("PARCEL_REFUSED");
        assertThat(refusedCount(sender.id())).isEqualTo(before);
        assertThat(audits(bidId, "PARCEL_REFUSED")).hasSize(1);
        // Le reste du refus ne change pas : l'événement part (remboursement, notification).
        assertThat(events.stream(ParcelRefusedEvent.class).filter(e -> bidId.equals(e.getBidId())))
                .singleElement().satisfies(event -> {
                    assertThat(event.getSenderId()).isEqualTo(sender.id());
                    assertThat(event.getTravelerId()).isEqualTo(fx.travelerId);
                    assertThat(event.getReason()).isEqualTo("Contenu interdit");
                });
    }

    @Test
    @DisplayName("refusingStandardParcelStillCounts : un colis ordinaire refusé compte toujours contre l'expéditeur")
    void refusingStandardParcelStillCounts() throws Exception {
        ShoppingBidFixtures.Sender standardSender = fx.sender();
        UUID bidId = bidNegotiationService.propose(fx.planeTrip(10).getId(), standardSender.uid(),
                proposal("STRIPE", null, null), new MockHttpServletRequest()).bidId();
        jdbc.update("UPDATE bids SET status = 'ACCEPTED', awaiting_payment_expires_at = NULL WHERE id = ?", bidId);
        int before = refusedCount(standardSender.id());

        refuse(bidId).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PARCEL_REFUSED"));

        assertThat(refusedCount(standardSender.id())).isEqualTo(before + 1);
    }

    // ── Photo envoyée par le voyageur ────────────────────────────────────────

    @Test
    @DisplayName("le voyageur du trajet téléverse sa photo pour un colis ACCEPTED sans scan en cours ; l'expéditeur non")
    void travelerUploadsReceptionPhotoOnAcceptedBid() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");
        String key = photo(bidId, "1700000000_DEPART");
        when(storage.storeImage(any(), any())).thenReturn(key);
        MockMultipartFile file = new MockMultipartFile("file", "photo.jpg", "image/jpeg",
                new byte[] {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, 0x00});

        mockMvc.perform(multipart("/storage/upload/tracking").file(file).param("bidId", bidId.toString())
                        .with(asTraveler()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.key").value(key));

        mockMvc.perform(multipart("/storage/upload/tracking").file(file).param("bidId", bidId.toString())
                        .with(as(sender.uid(), "SENDER")))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("la réponse de la réception se relit comme GET /bids/{id} : photos signées, poids reçu")
    void responseCarriesSignedPhotos() throws Exception {
        UUID bidId = shoppingBid("ACCEPTED");

        String body = receive(bidId, conform(bidId, "2.5")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        JsonNode urls = objectMapper.readTree(body).path("shopping").path("reception").path("photoUrls");
        assertThat(urls).hasSize(2);
        assertThat(urls.get(0).asText()).isEqualTo("https://r2.test/signed/" + photo(bidId, "1700000000_DEPART"));
    }
}
