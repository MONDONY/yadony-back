package com.yadony.api.shopping;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidNegotiationService;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.payments.StripeGateway;
import com.yadony.api.shopping.events.ShoppingParcelMovedEvent;
import com.yadony.api.shopping.events.ShoppingWaitChosenEvent;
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
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static com.yadony.api.shopping.ShoppingBidFixtures.proposal;
import static com.yadony.api.shopping.ShoppingBidFixtures.shopping;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Colis d'achat en ligne resté à quai (lot 5) : le client choisit d'attendre le prochain voyage du même voyageur
 * ({@code POST /bids/{id}/shopping/wait-next-trip}), le voyageur l'ajoute à l'un de ses trajets à venir
 * ({@code GET .../next-trips}, {@code POST .../next-trip}). Le prix du transport ne change pas, les kilos quittent
 * l'ancien trajet pour le nouveau, et un achat déjà reçu est remis au transport dans le même geste.
 */
@SpringBootTest
@ActiveProfiles({"e2e", "cancellation-fee"})
@AutoConfigureMockMvc
@RecordApplicationEvents
@TestPropertySource(properties = {"yadony.shopping.enabled=true", "yadony.shopping.catch-up-cron=-"})
@DisplayName("Emporter un achat reporté au voyage suivant (Postgres)")
class ShoppingNextTripIT {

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

    private record Parcel(UUID bidId, ShoppingBidFixtures.Sender sender, AnnouncementEntity trip) {
    }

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
                .thenReturn(new FirebaseContactService.Contact("+221770009911", null));
        when(storage.generatePresignedUrl(anyString(), any(Duration.class)))
                .thenAnswer(call -> "https://r2.test/signed/" + call.getArgument(0));
    }

    // ── Décor ────────────────────────────────────────────────────────────────

    private static RequestPostProcessor as(String uid, String... roles) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                Arrays.stream(roles).map(r -> new SimpleGrantedAuthority("ROLE_" + r)).toList()));
    }

    private RequestPostProcessor traveler() {
        return as(fx.travelerUid(), "TRAVELER");
    }

    private static RequestPostProcessor sender(Parcel parcel) {
        return as(parcel.sender().uid(), "SENDER");
    }

    /** Colis de 5 kg accepté sur un trajet parti il y a deux jours sans lui ; ses kilos sont pris sur ce trajet. */
    private Parcel leftBehind(boolean received) {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender sender = fx.sender();
        UUID bidId = bidNegotiationService.propose(trip.getId(), sender.uid(),
                proposal("STRIPE", shopping(7), new BigDecimal("40")), new MockHttpServletRequest()).bidId();
        jdbc.update("""
                UPDATE shopping_parcels
                SET state = ?, consent_at = now(), reception_label = 'Chez moi',
                    reception_street = '12 rue des Lilas', reception_postal_code = '75019',
                    reception_city = 'Paris', reception_country = 'FR', reception_recipient_name = 'Fatou Sylla',
                    deferred_at = now() at time zone 'utc', deferral_count = 1, origin_announcement_id = ?,
                    reminder_d2_sent_at = now(), reminder_d1_sent_at = now()
                WHERE bid_id = ?
                """, received ? "RECEIVED_DEFERRED" : "DEFERRED", trip.getId(), bidId);
        if (received) {
            jdbc.update("UPDATE shopping_parcels SET received_at = now(), received_conform = true, "
                    + "received_weight_kg = 4.80, received_photo_keys = ? WHERE bid_id = ?",
                    "tracking/" + bidId + "/1_DEPART.jpg", bidId);
        }
        jdbc.update("UPDATE bids SET status = 'ACCEPTED', awaiting_payment_expires_at = NULL, "
                + "handover_deadline = now() - interval '3 days', h2_alert_sent_at = now(), voyageur_confirmed = true "
                + "WHERE id = ?", bidId);
        jdbc.update("UPDATE announcements SET departure_date = current_date - 2, arrival_date = current_date - 1, "
                + "status = 'IN_PROGRESS', available_kg = 15 WHERE id = ?", trip.getId());
        return new Parcel(bidId, sender, trip);
    }

    private void clientWaits(Parcel parcel) throws Exception {
        choosesToWait(parcel).andExpect(status().isOk());
    }

    private ResultActions choosesToWait(Parcel parcel) throws Exception {
        return mockMvc.perform(post("/bids/{id}/shopping/wait-next-trip", parcel.bidId()).with(sender(parcel)));
    }

    private ResultActions move(Parcel parcel, UUID tripId) throws Exception {
        return mockMvc.perform(post("/bids/{id}/shopping/next-trip", parcel.bidId()).with(traveler())
                .contentType(MediaType.APPLICATION_JSON).content("{\"announcementId\":\"" + tripId + "\"}"));
    }

    /** « Annuler sans frais » : l'app dit sur quel trajet le client voyait son colis. */
    private ResultActions cancelShown(Parcel parcel, UUID shownTripId) throws Exception {
        return mockMvc.perform(put("/bids/{id}/cancel", parcel.bidId()).param("announcementId", shownTripId.toString())
                .with(sender(parcel)));
    }

    private UUID amendment(Parcel parcel, String status, String addedKg, String reservedKg) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO bid_amendments (id, bid_id, announcement_id, traveler_id, sender_id, rail, status, currency,
                    added_weight_kg, capacity_reserved_kg, net_amount, commission_amount, gross_amount, expires_at,
                    accepted_at)
                VALUES (?, ?, ?, ?, ?, 'STRIPE', ?, 'EUR', ?, ?, 16, 2, 18, now() + interval '1 day', now())
                """, id, parcel.bidId(), parcel.trip().getId(), fx.travelerId, parcel.sender().id(), status,
                new BigDecimal(addedKg), new BigDecimal(reservedKg));
        return id;
    }

    private interface Call {
        ResultActions run() throws Exception;
    }

    /** Statuts HTTP des deux appels lancés ensemble, dans l'ordre des arguments. */
    private static List<Integer> atTheSameTime(Call first, Call second) throws Exception {
        CyclicBarrier start = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Integer>> results = Stream.of(first, second).map(call -> pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return call.run().andReturn().getResponse().getStatus();
            })).toList();
            return List.of(results.get(0).get(30, TimeUnit.SECONDS), results.get(1).get(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    private JsonNode nextTrips(Parcel parcel) throws Exception {
        return objectMapper.readTree(mockMvc.perform(get("/bids/{id}/shopping/next-trips", parcel.bidId())
                .with(traveler())).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }

    private JsonNode read(RequestPostProcessor who, UUID bidId) throws Exception {
        return objectMapper.readTree(mockMvc.perform(get("/bids/{id}", bidId).with(who)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    private Map<String, Object> bidRow(UUID bidId) {
        return jdbc.queryForMap("SELECT status, announcement_id, h2_alert_sent_at, voyageur_confirmed, "
                + "handover_deadline, confirmation_code, negotiated_net_eur, negotiated_gross_eur FROM bids "
                + "WHERE id = ?", bidId);
    }

    private Map<String, Object> parcelRow(UUID bidId) {
        return jdbc.queryForMap("SELECT state, deferred_at, deferral_count, wait_next_trip_at, reminder_d2_sent_at, "
                + "reminder_d1_sent_at FROM shopping_parcels WHERE bid_id = ?", bidId);
    }

    private BigDecimal availableKg(UUID tripId) {
        return jdbc.queryForObject("SELECT available_kg FROM announcements WHERE id = ?", BigDecimal.class, tripId);
    }

    private List<String> audits(UUID bidId, String action) {
        return jdbc.queryForList("SELECT COALESCE(payload::text, '') FROM audit_log WHERE entity_id = ? AND action = ?",
                String.class, bidId, action);
    }

    private void assertNotMoved(Parcel parcel, AnnouncementEntity target, BigDecimal targetKg) {
        assertThat(bidRow(parcel.bidId()).get("announcement_id")).isEqualTo(parcel.trip().getId());
        assertThat(availableKg(target.getId())).isEqualByComparingTo(targetKg);
        assertThat(availableKg(parcel.trip().getId())).isEqualByComparingTo("15");
        assertThat(audits(parcel.bidId(), "SHOPPING_MOVED_TO_NEXT_TRIP")).isEmpty();
        assertThat(events.stream(ShoppingParcelMovedEvent.class)).isEmpty();
    }

    // ── Le client choisit d'attendre ─────────────────────────────────────────

    @Test
    @DisplayName("le client attend : choix gardé une fois, voyageur prévenu une fois, date du prochain voyage servie")
    void clientChoosesToWait() throws Exception {
        Parcel parcel = leftBehind(false);
        AnnouncementEntity later = fx.planeTrip(40);
        AnnouncementEntity next = fx.planeTrip(25);

        JsonNode before = read(sender(parcel), parcel.bidId()).path("shopping").path("nextTrip");
        assertThat(before.path("waitChosenAt").isMissingNode() || before.path("waitChosenAt").isNull()).isTrue();
        assertThat(before.path("departureDate").asText()).isEqualTo(next.getDepartureDate().toString());

        choosesToWait(parcel).andExpect(status().isOk())
                .andExpect(jsonPath("$.shopping.nextTrip.waitChosenAt").exists());
        Object chosenAt = parcelRow(parcel.bidId()).get("wait_next_trip_at");
        clientWaits(parcel);

        assertThat(parcelRow(parcel.bidId()).get("wait_next_trip_at")).isEqualTo(chosenAt).isNotNull();
        assertThat(events.stream(ShoppingWaitChosenEvent.class)).singleElement().satisfies(event -> {
            assertThat(event.bidId()).isEqualTo(parcel.bidId());
            assertThat(event.travelerId()).isEqualTo(fx.travelerId);
        });
        assertThat(audits(parcel.bidId(), "SHOPPING_WAIT_CHOSEN")).hasSize(1);
        assertThat(bidRow(parcel.bidId()).get("announcement_id")).as("rien ne part sans le voyageur")
                .isEqualTo(parcel.trip().getId());
        assertThat(later.getId()).isNotEqualTo(next.getId());
    }

    @Test
    @DisplayName("aucun autre voyage publié : date absente, jamais inventée")
    void noNextTripMeansNoDate() throws Exception {
        Parcel parcel = leftBehind(false);

        JsonNode nextTrip = read(sender(parcel), parcel.bidId()).path("shopping").path("nextTrip");

        assertThat(nextTrip.isObject()).isTrue();
        assertThat(nextTrip.path("departureDate").isMissingNode() || nextTrip.path("departureDate").isNull()).isTrue();
        assertThat(nextTrips(parcel).path("trips")).isEmpty();
    }

    @Test
    @DisplayName("colis pas reporté : ni choix ni ajout (409 shopping-not-deferred), et la fiche ne parle pas de prochain voyage")
    void onlyADeferredParcelCanWait() throws Exception {
        Parcel parcel = leftBehind(false);
        jdbc.update("UPDATE shopping_parcels SET state = 'CONSENTED', deferred_at = NULL WHERE bid_id = ?",
                parcel.bidId());
        AnnouncementEntity next = fx.planeTrip(25);

        choosesToWait(parcel).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("shopping-not-deferred"));
        move(parcel, next.getId()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("shopping-not-deferred"));
        assertThat(read(sender(parcel), parcel.bidId()).path("shopping").path("nextTrip").isObject()).isFalse();
    }

    @Test
    @DisplayName("droits : le client seul choisit d'attendre, le voyageur seul ajoute et lit ses trajets")
    void eachPartyKeepsItsRole() throws Exception {
        Parcel parcel = leftBehind(false);
        AnnouncementEntity next = fx.planeTrip(25);
        ShoppingBidFixtures.Sender stranger = fx.sender();
        String body = "{\"announcementId\":\"" + next.getId() + "\"}";

        mockMvc.perform(post("/bids/{id}/shopping/wait-next-trip", parcel.bidId())
                .with(as(stranger.uid(), "SENDER"))).andExpect(status().isForbidden());
        mockMvc.perform(post("/bids/{id}/shopping/wait-next-trip", parcel.bidId())
                .with(as(fx.travelerUid(), "TRAVELER", "SENDER"))).andExpect(status().isForbidden());
        for (RequestPostProcessor who : List.of(as(stranger.uid(), "SENDER", "TRAVELER"),
                as(parcel.sender().uid(), "SENDER", "TRAVELER"))) {
            mockMvc.perform(post("/bids/{id}/shopping/next-trip", parcel.bidId()).with(who)
                    .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isForbidden());
            mockMvc.perform(get("/bids/{id}/shopping/next-trips", parcel.bidId()).with(who))
                    .andExpect(status().isForbidden());
        }
        assertThat(parcelRow(parcel.bidId()).get("wait_next_trip_at")).isNull();
        assertNotMoved(parcel, next, new BigDecimal("20"));
    }

    // ── Le voyageur l'ajoute ─────────────────────────────────────────────────

    @Test
    @DisplayName("sans le choix du client : 409 shopping-next-trip-client-choice, rien ne bouge")
    void travelerCannotMoveWithoutTheClient() throws Exception {
        Parcel parcel = leftBehind(true);
        AnnouncementEntity next = fx.planeTrip(25);

        assertThat(nextTrips(parcel).path("clientWaits").asBoolean()).isFalse();
        move(parcel, next.getId()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("shopping-next-trip-client-choice"));
        assertNotMoved(parcel, next, new BigDecimal("20"));
    }

    @Test
    @DisplayName("achat pas encore reçu : il suit le nouveau trajet, kilos déplacés, rappels et report remis à zéro, réception normale ensuite")
    void movesAParcelNotYetReceived() throws Exception {
        Parcel parcel = leftBehind(false);
        AnnouncementEntity next = fx.planeTrip(25);
        clientWaits(parcel);

        move(parcel, next.getId()).andExpect(status().isOk())
                .andExpect(jsonPath("$.announcementId").value(next.getId().toString()))
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andExpect(jsonPath("$.shopping.state").value("CONSENTED"))
                .andExpect(jsonPath("$.shopping.deferredAt").doesNotExist())
                .andExpect(jsonPath("$.shopping.nextTrip").doesNotExist());

        assertThat(availableKg(parcel.trip().getId())).isEqualByComparingTo("20");
        assertThat(availableKg(next.getId())).isEqualByComparingTo("15");
        Map<String, Object> row = parcelRow(parcel.bidId());
        assertThat(row.get("wait_next_trip_at")).isNull();
        assertThat(row.get("reminder_d2_sent_at")).isNull();
        assertThat(row.get("reminder_d1_sent_at")).isNull();
        assertThat(row.get("deferral_count")).as("le compteur garde l'histoire").isEqualTo(1);
        Map<String, Object> bid = bidRow(parcel.bidId());
        assertThat(bid.get("h2_alert_sent_at")).isNull();
        assertThat(bid.get("voyageur_confirmed")).isEqualTo(false);
        assertThat(bid.get("handover_deadline")).as("celle du nouveau trajet").isNull();
        assertThat(audits(parcel.bidId(), "SHOPPING_MOVED_TO_NEXT_TRIP")).singleElement().satisfies(payload ->
                assertThat(payload).contains(parcel.trip().getId().toString()).contains(next.getId().toString())
                        .doesNotContain("Lilas").doesNotContain("Fatou"));
        assertThat(events.stream(ShoppingParcelMovedEvent.class)).singleElement().satisfies(event -> {
            assertThat(event.senderId()).isEqualTo(parcel.sender().id());
            assertThat(event.departureDate()).isEqualTo(next.getDepartureDate());
        });

        // La suite est celle d'un colis ordinaire de ce trajet : la réception le remet au transport.
        mockMvc.perform(post("/bids/{id}/shopping/reception", parcel.bidId()).with(traveler())
                .contentType(MediaType.APPLICATION_JSON).content("{\"photoKeys\":[\"tracking/" + parcel.bidId()
                        + "/9.jpg\"],\"weightKg\":4.9,\"conform\":true}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("HANDED_OVER"));
    }

    @Test
    @DisplayName("achat déjà chez le voyageur : ajouté et remis au transport dans le même geste, code de retrait créé")
    void movesAParcelAlreadyReceived() throws Exception {
        Parcel parcel = leftBehind(true);
        AnnouncementEntity next = fx.planeTrip(25);
        clientWaits(parcel);

        move(parcel, next.getId()).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("HANDED_OVER"))
                .andExpect(jsonPath("$.shopping.state").value("RECEIVED"));

        assertThat(bidRow(parcel.bidId()).get("announcement_id")).isEqualTo(next.getId());
        assertThat(bidRow(parcel.bidId()).get("confirmation_code")).isNotNull();
        assertThat(parcelRow(parcel.bidId()).get("deferred_at")).isNull();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tracking_events WHERE bid_id = ? AND event_type = 'DEPART' "
                + "AND scan_method = 'SHOPPING_RECEPTION'", Long.class, parcel.bidId())).isEqualTo(1);
    }

    @Test
    @DisplayName("photo de remise : celle de la dernière réception, jamais celle d'un ancien problème")
    void handoverKeepsThePhotoOfTheLastReception() throws Exception {
        Parcel parcel = leftBehind(true);
        String prefix = "tracking/" + parcel.bidId() + "/";
        jdbc.update("UPDATE shopping_parcels SET received_photo_keys = ? WHERE bid_id = ?",
                prefix + "1_abime.jpg," + prefix + "2_abime.jpg," + prefix + "3_conforme.jpg", parcel.bidId());
        AnnouncementEntity next = fx.planeTrip(25);
        clientWaits(parcel);

        move(parcel, next.getId()).andExpect(status().isOk());

        assertThat(jdbc.queryForObject("SELECT photo_url FROM tracking_events WHERE bid_id = ? AND event_type = 'DEPART'",
                String.class, parcel.bidId())).isEqualTo(prefix + "3_conforme.jpg");
    }

    @Test
    @DisplayName("colis en espèces : même ajout, montant dû au voyageur inchangé")
    void cashParcelMovesToo() throws Exception {
        Parcel parcel = leftBehind(true);
        jdbc.update("UPDATE bids SET payment_method = 'CASH' WHERE id = ?", parcel.bidId());
        AnnouncementEntity next = fx.planeTrip(25);
        jdbc.update("UPDATE announcements SET price_per_kg = 30 WHERE id = ?", next.getId());
        clientWaits(parcel);
        BigDecimal dueBefore = read(sender(parcel), parcel.bidId()).path("totalSenderAmountEur").decimalValue();

        move(parcel, next.getId()).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("HANDED_OVER"));

        assertThat(read(sender(parcel), parcel.bidId()).path("totalSenderAmountEur").decimalValue())
                .isEqualByComparingTo(dueBefore);
    }

    @Test
    @DisplayName("deux ajouts au même instant sur deux trajets : un seul gagne, les kilos ne sont pris qu'une fois")
    void twoMovesAtTheSameTimeKeepOnlyOne() throws Exception {
        Parcel parcel = leftBehind(false);
        AnnouncementEntity first = fx.planeTrip(25);
        AnnouncementEntity second = fx.planeTrip(26);
        clientWaits(parcel);

        List<Integer> statuses = atTheSameTime(() -> move(parcel, first.getId()),
                () -> move(parcel, second.getId()));

        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        assertThat(availableKg(first.getId()).add(availableKg(second.getId()))).as("5 kg pris une seule fois")
                .isEqualByComparingTo("35");
        assertThat(availableKg(parcel.trip().getId())).as("5 kg rendus une seule fois").isEqualByComparingTo("20");
        assertThat(audits(parcel.bidId(), "SHOPPING_MOVED_TO_NEXT_TRIP")).hasSize(1);
    }

    @Test
    @DisplayName("ajout envoyé deux fois : un seul déplacement, la seconde réponse rend le colis")
    void movingTwiceIsHarmless() throws Exception {
        Parcel parcel = leftBehind(false);
        AnnouncementEntity next = fx.planeTrip(25);
        clientWaits(parcel);

        move(parcel, next.getId()).andExpect(status().isOk());
        move(parcel, next.getId()).andExpect(status().isOk())
                .andExpect(jsonPath("$.announcementId").value(next.getId().toString()));

        assertThat(availableKg(next.getId())).isEqualByComparingTo("15");
        assertThat(audits(parcel.bidId(), "SHOPPING_MOVED_TO_NEXT_TRIP")).hasSize(1);
        assertThat(events.stream(ShoppingParcelMovedEvent.class)).hasSize(1);
    }

    @Test
    @DisplayName("plus assez de place : 409 capacity-insufficient avec les kilos restants, trajet listé mais marqué")
    void fullTripIsRefused() throws Exception {
        Parcel parcel = leftBehind(true);
        AnnouncementEntity next = fx.planeTrip(25);
        jdbc.update("UPDATE announcements SET available_kg = 4 WHERE id = ?", next.getId());
        clientWaits(parcel);

        JsonNode listed = nextTrips(parcel).path("trips");
        assertThat(listed).hasSize(1);
        assertThat(listed.get(0).path("fits").asBoolean()).isFalse();
        assertThat(listed.get(0).path("remainingKg").decimalValue()).isEqualByComparingTo("4");
        move(parcel, next.getId()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("capacity-insufficient"))
                .andExpect(jsonPath("$.remainingKg").value(4));
        assertNotMoved(parcel, next, new BigDecimal("4"));
        assertThat(read(sender(parcel), parcel.bidId()).path("shopping").path("nextTrip").path("departureDate").asText(""))
                .as("un trajet complet n'est pas annoncé au client").isIn("", "null");
    }

    @Test
    @DisplayName("trajets écartés : autre ville, parti, autre devise, bateau, masqué, d'un autre voyageur, inconnu")
    void onlyComparableTripsAreOffered() throws Exception {
        Parcel parcel = leftBehind(true);
        clientWaits(parcel);
        AnnouncementEntity good = fx.planeTrip(25);
        AnnouncementEntity otherCity = fx.planeTrip(26);
        jdbc.update("UPDATE announcements SET arrival_city = 'Bamako' WHERE id = ?", otherCity.getId());
        AnnouncementEntity gone = fx.planeTrip(27);
        jdbc.update("UPDATE announcements SET departure_date = current_date - 1 WHERE id = ?", gone.getId());
        AnnouncementEntity otherCurrency = fx.planeTrip(28);
        jdbc.update("UPDATE announcements SET currency = 'USD' WHERE id = ?", otherCurrency.getId());
        AnnouncementEntity boat = fx.planeTrip(29);
        jdbc.update("UPDATE announcements SET transport_mode = 'BOAT' WHERE id = ?", boat.getId());
        AnnouncementEntity hidden = fx.planeTrip(30);
        jdbc.update("UPDATE announcements SET hidden = true WHERE id = ?", hidden.getId());
        AnnouncementEntity cancelled = fx.planeTrip(31);
        jdbc.update("UPDATE announcements SET status = 'CANCELLED' WHERE id = ?", cancelled.getId());
        AnnouncementEntity foreign = new ShoppingBidFixtures(jdbc, announcementRepository).planeTrip(32);

        assertThat(nextTrips(parcel).path("trips")).singleElement().satisfies(trip -> {
            assertThat(trip.path("announcementId").asText()).isEqualTo(good.getId().toString());
            assertThat(trip.path("departureDate").asText()).isEqualTo(good.getDepartureDate().toString());
            assertThat(trip.path("fits").asBoolean()).isTrue();
        });
        for (UUID refused : List.of(otherCity.getId(), gone.getId(), otherCurrency.getId(), boat.getId(),
                hidden.getId(), cancelled.getId(), foreign.getId(), UUID.randomUUID(), parcel.trip().getId())) {
            move(parcel, refused).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("shopping-next-trip-not-possible"));
        }
        assertNotMoved(parcel, good, new BigDecimal("20"));
    }

    @Test
    @DisplayName("trajet au-delà des 60 jours d'attente promis au client : ni daté, ni proposé, ni accepté")
    void tripBeyondThePromisedWaitIsRefused() throws Exception {
        Parcel parcel = leftBehind(true);
        clientWaits(parcel);
        jdbc.update("UPDATE shopping_parcels SET deferred_at = (now() at time zone 'utc') - interval '20 days' "
                + "WHERE bid_id = ?", parcel.bidId());
        AnnouncementEntity tooLate = fx.planeTrip(41);

        assertThat(nextTrips(parcel).path("trips")).isEmpty();
        assertThat(read(sender(parcel), parcel.bidId()).path("shopping").path("nextTrip").path("departureDate").asText(""))
                .as("aucune date promise au client").isIn("", "null");
        move(parcel, tooLate.getId()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("shopping-next-trip-not-possible"));
        assertNotMoved(parcel, tooLate, new BigDecimal("20"));

        AnnouncementEntity lastDay = fx.planeTrip(40);
        assertThat(nextTrips(parcel).path("trips")).singleElement().satisfies(trip ->
                assertThat(trip.path("announcementId").asText()).isEqualTo(lastDay.getId().toString()));
        move(parcel, lastDay.getId()).andExpect(status().isOk());
    }

    @Test
    @DisplayName("ville écrite autrement (casse, accents, espaces) : c'est la même ville")
    void cityIsComparedLoosely() throws Exception {
        Parcel parcel = leftBehind(false);
        AnnouncementEntity next = fx.planeTrip(25);
        jdbc.update("UPDATE announcements SET arrival_city = '  DÀKAR ' WHERE id = ?", next.getId());

        assertThat(nextTrips(parcel).path("trips")).hasSize(1);
    }

    @Test
    @DisplayName("problème signalé et pas levé : 409 shopping-next-trip-problem")
    void openProblemBlocksTheMove() throws Exception {
        Parcel parcel = leftBehind(false);
        jdbc.update("UPDATE shopping_parcels SET state = 'PROBLEM', received_at = now(), received_conform = false, "
                + "problem_reason = 'DAMAGED' WHERE bid_id = ?", parcel.bidId());
        AnnouncementEntity next = fx.planeTrip(25);
        clientWaits(parcel);

        move(parcel, next.getId()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("shopping-next-trip-problem"));
        assertNotMoved(parcel, next, new BigDecimal("20"));
    }

    @Test
    @DisplayName("prix du transport inchangé, même pour un colis au tarif du trajet et un nouveau trajet plus cher")
    void agreedPriceDoesNotFollowTheNewTrip() throws Exception {
        Parcel parcel = leftBehind(false);
        jdbc.update("UPDATE bids SET negotiated_net_eur = NULL, negotiated_gross_eur = NULL WHERE id = ?",
                parcel.bidId());
        AnnouncementEntity next = fx.planeTrip(25);
        jdbc.update("UPDATE announcements SET price_per_kg = 30 WHERE id = ?", next.getId());
        clientWaits(parcel);
        BigDecimal paidBefore = read(sender(parcel), parcel.bidId()).path("totalSenderAmountEur").decimalValue();
        assertThat(read(traveler(), parcel.bidId()).path("totalNetAmountEur").decimalValue())
                .isEqualByComparingTo("40");

        move(parcel, next.getId()).andExpect(status().isOk());

        assertThat(read(traveler(), parcel.bidId()).path("totalNetAmountEur").decimalValue())
                .isEqualByComparingTo("40");
        assertThat(read(sender(parcel), parcel.bidId()).path("totalSenderAmountEur").decimalValue())
                .isEqualByComparingTo(paidBefore).isGreaterThan(new BigDecimal("40"));
        assertThat((BigDecimal) bidRow(parcel.bidId()).get("negotiated_net_eur")).isEqualByComparingTo("40");
    }

    @Test
    @DisplayName("modification acquise : ses kilos comptent dans la place, la suivent en base et reviennent au nouveau trajet")
    void acquiredAmendmentFollowsInTheDatabase() throws Exception {
        Parcel parcel = leftBehind(false);
        UUID amendmentId = amendment(parcel, "ACCEPTED", "2", "2");
        AnnouncementEntity next = fx.planeTrip(25);
        clientWaits(parcel);
        // Six kilos restants : assez pour le colis (5 kg), pas pour lui et ses 2 kg ajoutés.
        jdbc.update("UPDATE announcements SET available_kg = 6 WHERE id = ?", next.getId());
        move(parcel, next.getId()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("capacity-insufficient"));
        jdbc.update("UPDATE announcements SET available_kg = 20 WHERE id = ?", next.getId());

        move(parcel, next.getId()).andExpect(status().isOk());

        assertThat(availableKg(parcel.trip().getId())).as("5 kg et 2 kg rendus").isEqualByComparingTo("22");
        assertThat(availableKg(next.getId())).as("7 kg pris").isEqualByComparingTo("13");
        assertThat(jdbc.queryForObject("SELECT announcement_id FROM bid_amendments WHERE id = ?", UUID.class,
                amendmentId)).isEqualTo(next.getId());
    }

    @Test
    @DisplayName("ancien trajet au kilo libre : les kilos ajoutés et payés comptent aussi au nouveau trajet")
    void amendmentOfAFreeTripTakesItsKilosOnTheNewOne() throws Exception {
        Parcel parcel = leftBehind(false);
        jdbc.update("UPDATE announcements SET capacity_unit = 'KG_FREE' WHERE id = ?", parcel.trip().getId());
        amendment(parcel, "ACCEPTED", "2", "0");
        AnnouncementEntity next = fx.planeTrip(25);
        jdbc.update("UPDATE announcements SET available_kg = 6 WHERE id = ?", next.getId());
        clientWaits(parcel);

        assertThat(nextTrips(parcel).path("trips").path(0).path("fits").asBoolean()).isFalse();
        move(parcel, next.getId()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("capacity-insufficient"));
        jdbc.update("UPDATE announcements SET available_kg = 20 WHERE id = ?", next.getId());
        move(parcel, next.getId()).andExpect(status().isOk());

        assertThat(availableKg(next.getId())).as("7 kg pris").isEqualByComparingTo("13");
    }

    @Test
    @DisplayName("modification encore en attente : 409, elle se règle d'abord sur le trajet où elle a été demandée")
    void openAmendmentBlocksTheMove() throws Exception {
        Parcel parcel = leftBehind(false);
        amendment(parcel, "PROPOSED", "2", "0");
        AnnouncementEntity next = fx.planeTrip(25);
        clientWaits(parcel);

        move(parcel, next.getId()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("handover-amendment-pending"));
        assertNotMoved(parcel, next, new BigDecimal("20"));
    }

    @Test
    @DisplayName("ancien trajet sans autre colis : il se termine dès que le colis l'a quitté")
    void oldTripIsClosedOnceTheParcelLeft() throws Exception {
        Parcel parcel = leftBehind(true);
        AnnouncementEntity next = fx.planeTrip(25);
        clientWaits(parcel);

        move(parcel, next.getId()).andExpect(status().isOk());

        assertThat(jdbc.queryForObject("SELECT status FROM announcements WHERE id = ?", String.class,
                parcel.trip().getId())).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT status FROM announcements WHERE id = ?", String.class, next.getId()))
                .isEqualTo("ACTIVE");
    }

    // ── Annuler sans frais ───────────────────────────────────────────────────

    @Test
    @DisplayName("le client annule tant que rien n'est ajouté, achat déjà reçu compris ; le voyageur ne peut plus l'ajouter")
    void clientMayStillCancelForFree() throws Exception {
        for (boolean received : new boolean[] {false, true}) {
            Parcel parcel = leftBehind(received);
            AnnouncementEntity next = fx.planeTrip(25);
            clientWaits(parcel);

            mockMvc.perform(put("/bids/{id}/cancel", parcel.bidId()).with(sender(parcel))).andExpect(status().isOk());

            assertThat(bidRow(parcel.bidId()).get("status")).isEqualTo("CANCELLED");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM cancellation_fees WHERE bid_id = ?", Long.class,
                    parcel.bidId())).isZero();
            move(parcel, next.getId()).andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("shopping-not-deferred"));
            assertThat(availableKg(next.getId())).isEqualByComparingTo("20");
            // Déjà chez le voyageur : le client est prévenu qu'il a trente jours pour le faire récupérer.
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertThat(jdbc.queryForObject("SELECT stray_arrival_at IS NOT NULL FROM shopping_parcels "
                            + "WHERE bid_id = ?", Boolean.class, parcel.bidId())).isEqualTo(received));
        }
    }

    @Test
    @DisplayName("« Annuler sans frais » alors que le colis vient d'être ajouté : 409, rien d'annulé ; sans repère, comme avant")
    void cancellingForFreeAfterTheMoveIsRefused() throws Exception {
        Parcel parcel = leftBehind(false);
        AnnouncementEntity next = fx.planeTrip(25);
        clientWaits(parcel);
        move(parcel, next.getId()).andExpect(status().isOk());

        cancelShown(parcel, parcel.trip().getId()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("shopping-moved-to-next-trip"));
        assertThat(bidRow(parcel.bidId()).get("status")).isEqualTo("ACCEPTED");
        assertThat(audits(parcel.bidId(), "BID_CANCELLED")).isEmpty();

        cancelShown(parcel, next.getId()).andExpect(status().isOk());
        assertThat(bidRow(parcel.bidId()).get("status")).isEqualTo("CANCELLED");
    }

    @Test
    @DisplayName("annuler et ajouter au même instant : un seul gagne, jamais les deux")
    void cancelAndMoveAtTheSameTimeKeepOnlyOne() throws Exception {
        Parcel parcel = leftBehind(false);
        AnnouncementEntity next = fx.planeTrip(25);
        clientWaits(parcel);

        List<Integer> statuses = atTheSameTime(() -> cancelShown(parcel, parcel.trip().getId()),
                () -> move(parcel, next.getId()));

        assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        boolean cancelled = statuses.get(0) == 200;
        assertThat(bidRow(parcel.bidId()).get("status")).isEqualTo(cancelled ? "CANCELLED" : "ACCEPTED");
        assertThat(availableKg(next.getId())).isEqualByComparingTo(cancelled ? "20" : "15");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM cancellation_fees WHERE bid_id = ?", Long.class,
                parcel.bidId())).isZero();
    }

    @Test
    @DisplayName("nouveau report sur le trajet suivant : le client choisit à nouveau")
    void aSecondDeferralAsksTheClientAgain() throws Exception {
        Parcel parcel = leftBehind(false);
        AnnouncementEntity next = fx.planeTrip(25);
        clientWaits(parcel);
        move(parcel, next.getId()).andExpect(status().isOk());
        jdbc.update("UPDATE announcements SET departure_date = current_date - 1, status = 'IN_PROGRESS' WHERE id = ?",
                next.getId());
        jdbc.update("UPDATE shopping_parcels SET state = 'DEFERRED', deferred_at = now(), deferral_count = 2 "
                + "WHERE bid_id = ?", parcel.bidId());
        AnnouncementEntity third = fx.trip(TransportMode.PLANE, 60);

        move(parcel, third.getId()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("shopping-next-trip-client-choice"));
        assertThat(LocalDate.now(ZoneOffset.UTC)).isBefore(third.getDepartureDate());
    }
}
