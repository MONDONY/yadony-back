package com.yadony.api.shopping;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementService;
import com.yadony.api.matching.BidNegotiationService;
import com.yadony.api.payments.StripeGateway;
import com.yadony.api.shopping.events.ShoppingParcelDeferredEvent;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yadony.api.shopping.ShoppingBidFixtures.proposal;
import static com.yadony.api.shopping.ShoppingBidFixtures.shopping;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Rattrapage du report d'un achat en ligne (PostgreSQL embarqué) : la réception faite après l'heure de départ mais
 * avant la bascule horaire du trajet, un écouteur de départ perdu ou en échec, un trajet resté en cours alors que ses
 * seuls colis sont reportés. Le report complet = {@code deferred_at}, trajet d'origine, compteur, audit, événement.
 */
@SpringBootTest
@ActiveProfiles({"e2e", "cancellation-fee"})
@AutoConfigureMockMvc
@RecordApplicationEvents
@TestPropertySource(properties = "yadony.shopping.enabled=true")
@DisplayName("Rattrapage du report d'un colis achat en ligne (Postgres)")
class ShoppingDeferralCatchUpIT {

    private static EmbeddedPostgres postgres;

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired BidNegotiationService bidNegotiationService;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired AnnouncementService announcementService;
    @Autowired ShoppingDeferralCatchUpJob catchUpJob;
    @Autowired JdbcTemplate jdbc;
    @Autowired ApplicationEvents events;

    @MockitoBean StripeGateway stripeGateway;
    @MockitoBean FirebaseContactService firebaseContact;
    @MockitoBean StorageService storage;
    @MockitoSpyBean ShoppingDeferralService deferralService;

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
        when(firebaseContact.getContact(anyString()))
                .thenReturn(new FirebaseContactService.Contact("+221770009911", null));
        when(storage.generatePresignedUrl(anyString(), any(Duration.class)))
                .thenAnswer(call -> "https://r2.test/signed/" + call.getArgument(0));
    }

    // ── Décor ────────────────────────────────────────────────────────────────

    private record Parcel(UUID bidId, ShoppingBidFixtures.Sender sender) {}

    private Parcel shoppingBid(AnnouncementEntity trip, String status) {
        ShoppingBidFixtures.Sender sender = fx.sender();
        UUID bidId = bidNegotiationService.propose(trip.getId(), sender.uid(),
                proposal("STRIPE", shopping(3), new BigDecimal("40")), new MockHttpServletRequest()).bidId();
        jdbc.update("""
                UPDATE shopping_parcels
                SET state = 'CONSENTED', consent_at = now(), reception_label = 'Chez moi',
                    reception_street = '12 rue des Lilas', reception_postal_code = '75019',
                    reception_city = 'Paris', reception_country = 'FR', reception_recipient_name = 'Fatou Sylla'
                WHERE bid_id = ?
                """, bidId);
        jdbc.update("UPDATE bids SET status = ?, awaiting_payment_expires_at = NULL WHERE id = ?", status, bidId);
        return new Parcel(bidId, sender);
    }

    private Parcel standardBid(AnnouncementEntity trip, String status) {
        ShoppingBidFixtures.Sender sender = fx.sender();
        UUID bidId = bidNegotiationService.propose(trip.getId(), sender.uid(),
                proposal("STRIPE", null, null), new MockHttpServletRequest()).bidId();
        jdbc.update("UPDATE bids SET status = ?, awaiting_payment_expires_at = NULL WHERE id = ?", status, bidId);
        return new Parcel(bidId, sender);
    }

    /** Le trajet est parti il y a deux jours (heure inconnue : la date seule fait foi). */
    private void depart(AnnouncementEntity trip) {
        jdbc.update("UPDATE announcements SET departure_date = current_date - 2, arrival_date = current_date - 1 "
                + "WHERE id = ?", trip.getId());
    }

    private void setTripStatus(AnnouncementEntity trip, String status) {
        jdbc.update("UPDATE announcements SET status = ? WHERE id = ?", status, trip.getId());
    }

    /** Trajet parti et déjà « En cours » : l'écouteur de départ n'a pas (encore) reporté ses colis. */
    private AnnouncementEntity inProgressTrip() {
        AnnouncementEntity trip = fx.planeTrip(10);
        return trip;
    }

    private void makeInProgress(AnnouncementEntity trip) {
        depart(trip);
        setTripStatus(trip, "IN_PROGRESS");
    }

    private Map<String, Object> parcelRow(UUID bidId) {
        return jdbc.queryForMap("SELECT state, deferred_at, deferral_count, origin_announcement_id "
                + "FROM shopping_parcels WHERE bid_id = ?", bidId);
    }

    private String bidStatus(UUID bidId) {
        return jdbc.queryForObject("SELECT status FROM bids WHERE id = ?", String.class, bidId);
    }

    private String tripStatus(AnnouncementEntity trip) {
        return jdbc.queryForObject("SELECT status FROM announcements WHERE id = ?", String.class, trip.getId());
    }

    private long audits(UUID bidId) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE entity_id = ? AND action = 'SHOPPING_DEFERRED'",
                Long.class, bidId);
    }

    private long deferredEvents(UUID bidId) {
        return events.stream(ShoppingParcelDeferredEvent.class).filter(e -> bidId.equals(e.bidId())).count();
    }

    private long feeRows(UUID bidId) {
        return jdbc.queryForObject("SELECT count(*) FROM cancellation_fees WHERE bid_id = ?", Long.class, bidId);
    }

    private static RequestPostProcessor as(String uid, String role) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role))));
    }

    private void assertFullyDeferred(UUID bidId, UUID tripId) {
        Map<String, Object> row = parcelRow(bidId);
        assertThat(row.get("deferred_at")).isNotNull();
        assertThat(row.get("origin_announcement_id")).isEqualTo(tripId);
        assertThat(row.get("deferral_count")).isEqualTo(1);
        assertThat(audits(bidId)).isEqualTo(1);
        assertThat(deferredEvents(bidId)).isEqualTo(1);
    }

    // ── Réception entre l'heure de départ et la bascule du trajet ────────────

    @Test
    @DisplayName("receptionAfterDepartureThenTripGoesInProgressCompletesDeferral : la réception pose deferred_at, la bascule finit le report")
    void receptionAfterDepartureThenTripGoesInProgressCompletesDeferral() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        depart(trip);

        mockMvc.perform(post("/bids/{id}/shopping/reception", parcel.bidId()).with(as(fx.travelerUid(), "TRAVELER"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "photoKeys", List.of("tracking/" + parcel.bidId() + "/1700000000_DEPART.jpg"),
                                "weightKg", new BigDecimal("2.5"), "conform", true))))
                .andExpect(status().isOk());

        Map<String, Object> afterReception = parcelRow(parcel.bidId());
        assertThat(afterReception.get("state")).isEqualTo("RECEIVED_DEFERRED");
        assertThat(afterReception.get("deferred_at")).isNotNull();
        assertThat(afterReception.get("origin_announcement_id")).as("le départ complète le report").isNull();
        assertThat(afterReception.get("deferral_count")).isEqualTo(0);
        assertThat(tripStatus(trip)).isEqualTo("ACTIVE");

        announcementService.triggerInProgressTransitionsForTraveler(fx.travelerUid());

        assertFullyDeferred(parcel.bidId(), trip.getId());
        assertThat(parcelRow(parcel.bidId()).get("state")).as("l'état reçu est gardé").isEqualTo("RECEIVED_DEFERRED");
        assertThat(bidStatus(parcel.bidId())).isEqualTo("ACCEPTED");
        assertThat(tripStatus(trip)).as("seul colis en vol, reporté : le trajet se termine").isEqualTo("COMPLETED");
    }

    // ── Rattrapage ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("catchUpDefersBidMissedByTheListener : report complet, puis annulation sans frais")
    void catchUpDefersBidMissedByTheListener() throws Exception {
        AnnouncementEntity trip = inProgressTrip();
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        makeInProgress(trip);

        catchUpJob.catchUpAt(LocalDateTime.now(ZoneOffset.UTC));

        assertFullyDeferred(parcel.bidId(), trip.getId());
        assertThat(parcelRow(parcel.bidId()).get("state")).isEqualTo("DEFERRED");
        assertThat(bidStatus(parcel.bidId())).isEqualTo("ACCEPTED");

        mockMvc.perform(put("/bids/{id}/cancel", parcel.bidId()).with(as(parcel.sender().uid(), "SENDER")))
                .andExpect(status().isOk());

        assertThat(bidStatus(parcel.bidId())).isEqualTo("CANCELLED");
        assertThat(feeRows(parcel.bidId())).as("aucune retenue sur un colis reporté").isZero();
    }

    @Test
    @DisplayName("catchUpIsIdempotent : deux passages, compteur à 1 et un seul audit")
    void catchUpIsIdempotent() {
        AnnouncementEntity trip = inProgressTrip();
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        makeInProgress(trip);

        catchUpJob.catchUpAt(LocalDateTime.now(ZoneOffset.UTC));
        catchUpJob.catchUpAt(LocalDateTime.now(ZoneOffset.UTC));

        assertFullyDeferred(parcel.bidId(), trip.getId());
    }

    @Test
    @DisplayName("catchUpCompletesTripWithOnlyDeferredBids : trajet en cours dont les seuls colis sont reportés")
    void catchUpCompletesTripWithOnlyDeferredBids() {
        AnnouncementEntity trip = inProgressTrip();
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        makeInProgress(trip);
        // Report déjà complet (la fin de trajet déclenchée par l'événement s'est perdue).
        jdbc.update("UPDATE shopping_parcels SET state = 'DEFERRED', deferred_at = now(), deferral_count = 1, "
                + "origin_announcement_id = ? WHERE bid_id = ?", trip.getId(), parcel.bidId());

        catchUpJob.catchUpAt(LocalDateTime.now(ZoneOffset.UTC));

        assertThat(tripStatus(trip)).isEqualTo("COMPLETED");
        assertThat(parcelRow(parcel.bidId()).get("deferral_count")).as("rien n'est reporté deux fois").isEqualTo(1);
        assertThat(audits(parcel.bidId())).isZero();
    }

    @Test
    @DisplayName("catchUpLeavesTripOpenWhenAStandardBidIsInFlight : un colis ordinaire remis retient le trajet")
    void catchUpLeavesTripOpenWhenAStandardBidIsInFlight() {
        AnnouncementEntity trip = inProgressTrip();
        Parcel deferred = shoppingBid(trip, "ACCEPTED");
        Parcel inFlight = standardBid(trip, "HANDED_OVER");
        makeInProgress(trip);
        jdbc.update("UPDATE shopping_parcels SET state = 'DEFERRED', deferred_at = now(), deferral_count = 1, "
                + "origin_announcement_id = ? WHERE bid_id = ?", trip.getId(), deferred.bidId());

        catchUpJob.catchUpAt(LocalDateTime.now(ZoneOffset.UTC));

        assertThat(tripStatus(trip)).isEqualTo("IN_PROGRESS");
        assertThat(bidStatus(inFlight.bidId())).isEqualTo("HANDED_OVER");
    }

    @Test
    @DisplayName("oneFailingBidDoesNotBlockTheOthers : l'échec d'un colis n'arrête pas le rattrapage des autres")
    void oneFailingBidDoesNotBlockTheOthers() {
        AnnouncementEntity trip = inProgressTrip();
        Parcel failing = shoppingBid(trip, "ACCEPTED");
        Parcel healthy = shoppingBid(trip, "ACCEPTED");
        makeInProgress(trip);
        doThrow(new IllegalStateException("boom")).when(deferralService).deferIfNeeded(eq(failing.bidId()), any());

        catchUpJob.catchUpAt(LocalDateTime.now(ZoneOffset.UTC));

        assertThat(parcelRow(failing.bidId()).get("deferred_at")).isNull();
        assertFullyDeferred(healthy.bidId(), trip.getId());
    }
}
