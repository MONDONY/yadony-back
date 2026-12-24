package com.yadony.api.shopping;

import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.AnnouncementCompletionListener;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementService;
import com.yadony.api.matching.BidNegotiationService;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidScheduler;
import com.yadony.api.matching.NoShowScheduler;
import com.yadony.api.matching.events.AnnouncementInProgressEvent;
import com.yadony.api.matching.events.BidExpiredOnDepartureEvent;
import com.yadony.api.matching.events.BidRejectedEvent;
import com.yadony.api.payments.RefundProcessor;
import com.yadony.api.payments.StripeGateway;
import com.yadony.api.shopping.events.ShoppingParcelDeferredEvent;
import com.yadony.api.shopping.events.ShoppingStrayArrivalEvent;
import com.yadony.api.tracking.declaration.HandoverDeclarationRepository;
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
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yadony.api.shopping.ShoppingBidFixtures.proposal;
import static com.yadony.api.shopping.ShoppingBidFixtures.shopping;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Tâches automatiques et départ du trajet, sur PostgreSQL embarqué : un colis achat en ligne n'est jamais expiré,
 * annulé ni déclaré en absence par les tâches existantes. Au départ, s'il n'est pas reçu, il est reporté (il reste
 * accepté, annulable sans frais) ; un colis ordinaire garde exactement ses règles d'avant.
 */
@SpringBootTest
@ActiveProfiles({"e2e", "cancellation-fee"})
@AutoConfigureMockMvc
@RecordApplicationEvents
@TestPropertySource(properties = "yadony.shopping.enabled=true")
@DisplayName("Colis achat en ligne : tâches automatiques et départ du trajet (Postgres)")
class ShoppingAutomationIT {

    private static EmbeddedPostgres postgres;

    @Autowired MockMvc mockMvc;
    @Autowired BidNegotiationService bidNegotiationService;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired AnnouncementService announcementService;
    @Autowired AnnouncementCompletionListener completionListener;
    @Autowired ShoppingDepartureListener departureListener;
    @Autowired BidRepository bidRepository;
    @Autowired BidScheduler bidScheduler;
    @Autowired NoShowScheduler noShowScheduler;
    @Autowired HandoverDeclarationRepository declarations;
    @Autowired JdbcTemplate jdbc;
    @Autowired ApplicationEvents events;

    @MockitoBean StripeGateway stripeGateway;
    @MockitoBean FirebaseContactService firebaseContact;
    @MockitoBean StorageService storage;
    // Remboursement : la chaîne annulation, événement, paiement du colis, processRefund est réellement parcourue
    // (ligne payments réelle) ; seul l'appel à Stripe, statique, est court-circuité.
    @MockitoSpyBean RefundProcessor refundProcessor;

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

    /** Colis achat en ligne (fiche {@code CONSENTED}) sur {@code trip}, dans le statut voulu. */
    private Parcel shoppingBid(AnnouncementEntity trip, String status) {
        ShoppingBidFixtures.Sender sender = fx.sender();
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
        return new Parcel(bidId, sender);
    }

    /** Colis ordinaire sur {@code trip}, dans le statut voulu. */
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

    private void markDeferred(UUID bidId) {
        jdbc.update("UPDATE shopping_parcels SET state = 'DEFERRED', deferred_at = now(), deferral_count = 1 "
                + "WHERE bid_id = ?", bidId);
    }

    private Map<String, Object> bidRow(UUID bidId) {
        return jdbc.queryForMap("SELECT status, no_show_at, h2_alert_sent_at FROM bids WHERE id = ?", bidId);
    }

    private Map<String, Object> parcelRow(UUID bidId) {
        return jdbc.queryForMap("SELECT state, deferred_at, deferral_count, origin_announcement_id "
                + "FROM shopping_parcels WHERE bid_id = ?", bidId);
    }

    private String tripStatus(AnnouncementEntity trip) {
        return jdbc.queryForObject("SELECT status FROM announcements WHERE id = ?", String.class, trip.getId());
    }

    private List<String> audits(UUID bidId, String action) {
        return jdbc.queryForList("SELECT COALESCE(payload::text, '') FROM audit_log WHERE entity_id = ? AND action = ?",
                String.class, bidId, action);
    }

    /** Paiement séquestré du colis (ligne réelle) : sans lui, l'annulation n'aurait rien à rembourser. */
    private UUID escrowPayment(UUID bidId) {
        UUID paymentId = UUID.randomUUID();
        jdbc.update("INSERT INTO payments (id, bid_id, stripe_payment_intent_id, amount, currency, commission_amount, "
                + "status, legacy_destination_charge, disputed, created_at, updated_at) "
                + "VALUES (?, ?, ?, 44.80, 'EUR', 3.60, 'ESCROW', false, false, NOW(), NOW())",
                paymentId, bidId, "pi_" + paymentId);
        doReturn(true).when(refundProcessor).processRefund(eq(paymentId), eq("PAYMENT_REFUNDED_BID_REJECTED"),
                eq(bidId), org.mockito.ArgumentMatchers.anyMap());
        return paymentId;
    }

    private void assertRefundTriggered(UUID paymentId, UUID bidId) {
        verify(refundProcessor, timeout(10_000)).processRefund(eq(paymentId), eq("PAYMENT_REFUNDED_BID_REJECTED"),
                eq(bidId), org.mockito.ArgumentMatchers.anyMap());
    }

    private long feeRows(UUID bidId) {
        return jdbc.queryForObject("SELECT count(*) FROM cancellation_fees WHERE bid_id = ?", Long.class, bidId);
    }

    private static RequestPostProcessor asSender(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                Arrays.stream(new String[] {"SENDER"}).map(r -> new SimpleGrantedAuthority("ROLE_" + r)).toList()));
    }

    // ── Les quatre requêtes des tâches automatiques ──────────────────────────

    @Test
    @DisplayName("noShowJobIgnoresShoppingBid : date limite et départ passés, colis jamais déclaré en absence")
    void noShowJobIgnoresShoppingBid() {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        depart(trip);
        jdbc.update("UPDATE bids SET handover_deadline = now() at time zone 'utc' - interval '3 days' WHERE id = ?",
                parcel.bidId());
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

        assertThat(bidRepository.findNoShowBids(now.minusHours(1), now.minusHours(24)))
                .extracting(b -> b.getId()).doesNotContain(parcel.bidId());
        noShowScheduler.detectNoShows();

        assertThat(bidRow(parcel.bidId()).get("status")).isEqualTo("ACCEPTED");
        assertThat(bidRow(parcel.bidId()).get("no_show_at")).isNull();
    }

    @Test
    @DisplayName("noShowJobStillCatchesStandardBid : le colis ordinaire dans la même situation est toujours repéré")
    void noShowJobStillCatchesStandardBid() {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = standardBid(trip, "ACCEPTED");
        depart(trip);
        jdbc.update("UPDATE bids SET handover_deadline = now() at time zone 'utc' - interval '3 days' WHERE id = ?",
                parcel.bidId());
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

        assertThat(bidRepository.findNoShowBids(now.minusHours(1), now.minusHours(24)))
                .extracting(b -> b.getId()).contains(parcel.bidId());
    }

    @Test
    @DisplayName("h2AlertIgnoresShoppingBid : pas de rappel « 2 h pour remettre votre colis » pour un achat en ligne")
    void h2AlertIgnoresShoppingBid() {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel shopping = shoppingBid(trip, "ACCEPTED");
        Parcel standard = standardBid(trip, "ACCEPTED");
        jdbc.update("UPDATE bids SET handover_deadline = now() at time zone 'utc' + interval '1 hour', "
                + "voyageur_confirmed = false, h2_alert_sent_at = NULL WHERE id IN (?, ?)",
                shopping.bidId(), standard.bidId());
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

        assertThat(bidRepository.findBidsNeedingH2Alert(now, now.plusHours(2)))
                .extracting(b -> b.getId()).contains(standard.bidId()).doesNotContain(shopping.bidId());
        bidScheduler.scanAndSendH2Alerts();

        assertThat(bidRow(shopping.bidId()).get("h2_alert_sent_at")).isNull();
        assertThat(bidRow(standard.bidId()).get("h2_alert_sent_at")).isNotNull();
    }

    @Test
    @DisplayName("declarationRemindersIgnoreShoppingBid : ni question « avez-vous remis ? » ni litige de remise")
    void declarationRemindersIgnoreShoppingBid() {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel shopping = shoppingBid(trip, "ACCEPTED");
        Parcel standard = standardBid(trip, "ACCEPTED");
        depart(trip);
        jdbc.update("UPDATE bids SET handover_deadline = now() at time zone 'utc' + interval '1 hour' "
                + "WHERE id IN (?, ?)", shopping.bidId(), standard.bidId());
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);

        assertThat(declarations.findHandoverAskCandidates(now.plusHours(2), now.minusHours(24)))
                .contains(standard.bidId()).doesNotContain(shopping.bidId());
        assertThat(declarations.findHandoverEscalationCandidates(LocalDate.now(ZoneOffset.UTC).plusDays(1)))
                .contains(standard.bidId()).doesNotContain(shopping.bidId());
    }

    // ── Départ du trajet ─────────────────────────────────────────────────────

    @Test
    @DisplayName("departureDefersUnreceivedShoppingBid : reste ACCEPTED, fiche DEFERRED, compteur 1, rien d'expiré")
    void departureDefersUnreceivedShoppingBid() {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        depart(trip);

        announcementService.triggerInProgressTransitionsForTraveler(fx.travelerUid());

        assertThat(bidRow(parcel.bidId()).get("status")).isEqualTo("ACCEPTED");
        assertThat(bidRow(parcel.bidId()).get("no_show_at")).isNull();
        Map<String, Object> row = parcelRow(parcel.bidId());
        assertThat(row.get("state")).isEqualTo("DEFERRED");
        assertThat(row.get("deferred_at")).isNotNull();
        assertThat(row.get("deferral_count")).isEqualTo(1);
        assertThat(row.get("origin_announcement_id")).isEqualTo(trip.getId());
        assertThat(audits(parcel.bidId(), "SHOPPING_DEFERRED")).singleElement().satisfies(payload -> assertThat(payload)
                .contains(trip.getId().toString()).doesNotContain("Fatou").doesNotContain("Zara"));
        assertThat(events.stream(ShoppingParcelDeferredEvent.class)
                .filter(e -> parcel.bidId().equals(e.bidId()))).singleElement().satisfies(e -> {
                    assertThat(e.senderId()).isEqualTo(parcel.sender().id());
                    assertThat(e.travelerId()).isEqualTo(fx.travelerId);
                    assertThat(e.announcementId()).isEqualTo(trip.getId());
                });
        assertThat(events.stream(BidExpiredOnDepartureEvent.class)
                .filter(e -> parcel.bidId().equals(e.getBidId()))).isEmpty();
    }

    @Test
    @DisplayName("un second événement de départ ne reporte pas deux fois le colis du même trajet")
    void secondDepartureEventDoesNotDeferTwice() {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        depart(trip);
        announcementService.triggerInProgressTransitionsForTraveler(fx.travelerUid());

        departureListener.onTripDeparted(new AnnouncementInProgressEvent(trip.getId(), fx.travelerId));
        departureListener.onTripDeparted(new AnnouncementInProgressEvent(trip.getId(), fx.travelerId));

        assertThat(parcelRow(parcel.bidId()).get("deferral_count")).isEqualTo(1);
        assertThat(audits(parcel.bidId(), "SHOPPING_DEFERRED")).hasSize(1);
        assertThat(events.stream(ShoppingParcelDeferredEvent.class)
                .filter(e -> parcel.bidId().equals(e.bidId()))).hasSize(1);
    }

    @Test
    @DisplayName("le départ ne touche pas un colis déjà remis, complète le report d'un colis reçu après l'heure de départ ; un problème garde son état")
    void departureLeavesReceivedParcelsAlone() {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel handedOver = shoppingBid(trip, "HANDED_OVER");
        jdbc.update("UPDATE shopping_parcels SET state = 'RECEIVED', received_at = now() WHERE bid_id = ?",
                handedOver.bidId());
        Parcel receivedDeferred = shoppingBid(trip, "ACCEPTED");
        jdbc.update("UPDATE shopping_parcels SET state = 'RECEIVED_DEFERRED', received_at = now(), "
                + "deferred_at = now() WHERE bid_id = ?", receivedDeferred.bidId());
        Parcel problem = shoppingBid(trip, "ACCEPTED");
        jdbc.update("UPDATE shopping_parcels SET state = 'PROBLEM', problem_reason = 'DAMAGED' WHERE bid_id = ?",
                problem.bidId());
        depart(trip);

        announcementService.triggerInProgressTransitionsForTraveler(fx.travelerUid());

        assertThat(parcelRow(handedOver.bidId()).get("state")).isEqualTo("RECEIVED");
        assertThat(parcelRow(handedOver.bidId()).get("deferred_at")).isNull();
        assertThat(parcelRow(receivedDeferred.bidId()).get("state")).isEqualTo("RECEIVED_DEFERRED");
        assertThat(parcelRow(receivedDeferred.bidId()).get("deferral_count")).isEqualTo(1);
        assertThat(parcelRow(receivedDeferred.bidId()).get("origin_announcement_id")).isEqualTo(trip.getId());
        assertThat(parcelRow(problem.bidId()).get("state")).isEqualTo("PROBLEM");
        assertThat(parcelRow(problem.bidId()).get("deferred_at")).as("le report est acté malgré le problème")
                .isNotNull();
        assertThat(parcelRow(problem.bidId()).get("deferral_count")).isEqualTo(1);
        assertThat(audits(handedOver.bidId(), "SHOPPING_DEFERRED")).isEmpty();
        assertThat(audits(receivedDeferred.bidId(), "SHOPPING_DEFERRED")).hasSize(1);
        assertThat(audits(problem.bidId(), "SHOPPING_DEFERRED")).hasSize(1);
    }

    @Test
    @DisplayName("un colis ordinaire au départ n'est jamais reporté")
    void departureDoesNotDeferStandardBid() {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = standardBid(trip, "ACCEPTED");
        depart(trip);

        announcementService.triggerInProgressTransitionsForTraveler(fx.travelerUid());

        assertThat(bidRow(parcel.bidId()).get("status")).isEqualTo("ACCEPTED");
        assertThat(events.stream(ShoppingParcelDeferredEvent.class)
                .filter(e -> parcel.bidId().equals(e.bidId()))).isEmpty();
        assertThat(tripStatus(trip)).isEqualTo("IN_PROGRESS");
    }

    @Test
    @DisplayName("unpaidShoppingBidStillExpiresAtDeparture : une demande pas conclue garde la règle d'expiration")
    void unpaidShoppingBidStillExpiresAtDeparture() {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel escrowed = shoppingBid(trip, "PAYMENT_ESCROWED");
        Parcel pending = shoppingBid(trip, "PENDING");
        Parcel accepted = shoppingBid(trip, "ACCEPTED");
        depart(trip);

        announcementService.triggerInProgressTransitionsForTraveler(fx.travelerUid());

        assertThat(bidRow(escrowed.bidId()).get("status")).isEqualTo("EXPIRED");
        assertThat(bidRow(pending.bidId()).get("status")).isEqualTo("EXPIRED");
        assertThat(bidRow(accepted.bidId()).get("status")).isEqualTo("ACCEPTED");
        assertThat(events.stream(BidExpiredOnDepartureEvent.class)
                .filter(e -> escrowed.bidId().equals(e.getBidId()))).hasSize(1);
        assertThat(parcelRow(escrowed.bidId()).get("deferred_at")).isNull();
    }

    // ── Fin du trajet ────────────────────────────────────────────────────────

    @Test
    @DisplayName("tripCompletesDespiteDeferredShoppingBid : colis ordinaire livré + colis reporté, trajet COMPLETED")
    void tripCompletesDespiteDeferredShoppingBid() {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel delivered = standardBid(trip, "COMPLETED");
        Parcel deferred = shoppingBid(trip, "ACCEPTED");
        markDeferred(deferred.bidId());
        depart(trip);
        setTripStatus(trip, "IN_PROGRESS");

        assertThat(completionListener.completeIfDone(trip.getId())).isTrue();

        assertThat(tripStatus(trip)).isEqualTo("COMPLETED");
        assertThat(bidRow(delivered.bidId()).get("status")).isEqualTo("COMPLETED");
        assertThat(bidRow(deferred.bidId()).get("status")).as("le colis reporté reste accepté").isEqualTo("ACCEPTED");
    }

    @Test
    @DisplayName("un colis achat en ligne accepté, pas encore reporté, retient toujours le trajet en cours")
    void nonDeferredShoppingBidKeepsTripInProgress() {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel delivered = standardBid(trip, "COMPLETED");
        Parcel accepted = shoppingBid(trip, "ACCEPTED");
        depart(trip);
        setTripStatus(trip, "IN_PROGRESS");

        assertThat(completionListener.completeIfDone(trip.getId())).isFalse();

        assertThat(tripStatus(trip)).isEqualTo("IN_PROGRESS");
        assertThat(bidRow(delivered.bidId()).get("status")).isEqualTo("COMPLETED");
        assertThat(parcelRow(accepted.bidId()).get("deferred_at")).isNull();
    }

    @Test
    @DisplayName("un trajet qui ne porte que des colis reportés se termine dès leur report, au départ")
    void tripWithOnlyDeferredShoppingBidsCompletesAtDeparture() {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        depart(trip);

        announcementService.triggerInProgressTransitionsForTraveler(fx.travelerUid());

        assertThat(parcelRow(parcel.bidId()).get("state")).isEqualTo("DEFERRED");
        assertThat(tripStatus(trip)).isEqualTo("COMPLETED");
    }

    // ── Annulation d'un colis reporté ────────────────────────────────────────

    @Test
    @DisplayName("cancellingDeferredShoppingBidIsFreeAndRefunds : trajet parti, annulation sans frais ni fiabilité, remboursement lancé")
    void cancellingDeferredShoppingBidIsFreeAndRefunds() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        Parcel byTraveler = shoppingBid(trip, "ACCEPTED");
        markDeferred(parcel.bidId());
        markDeferred(byTraveler.bidId());
        depart(trip);
        setTripStatus(trip, "IN_PROGRESS");

        UUID paymentId = escrowPayment(parcel.bidId());

        mockMvc.perform(put("/bids/{id}/cancel", parcel.bidId()).with(asSender(parcel.sender().uid())))
                .andExpect(status().isOk());

        assertThat(bidRow(parcel.bidId()).get("status")).isEqualTo("CANCELLED");
        assertThat(feeRows(parcel.bidId())).as("aucune retenue sur un colis reporté").isZero();
        assertRefundTriggered(paymentId, parcel.bidId());
        assertThat(events.stream(BidRejectedEvent.class).filter(e -> parcel.bidId().equals(e.getBidId())))
                .singleElement().satisfies(e -> assertThat(e.getReason())
                        .isEqualTo(BidRejectedEvent.REASON_CANCELLED_BY_SENDER));
        // Un achat reporté n'est la faute de personne : l'annuler ne compte pas dans la fiabilité de l'expéditeur.
        assertThat(senderCancellations(parcel.sender().id())).as("fiabilité de l'expéditeur").isZero();
        assertThat(auditCount(parcel.sender().id(), "SENDER_CANCELLATION_COUNTED")).isZero();

        // Ni dans celle du voyageur, qui se retire d'un colis reporté.
        mockMvc.perform(put("/bids/{id}/cancel", byTraveler.bidId()).with(asTraveler(fx.travelerUid())))
                .andExpect(status().isOk());

        assertThat(bidRow(byTraveler.bidId()).get("status")).isEqualTo("CANCELLED");
        assertThat(travelerCancellations()).as("fiabilité du voyageur").isZero();
        assertThat(auditCount(byTraveler.bidId(), "BID_CANCELLED_BY_TRAVELER_COUNTED")).isZero();
        assertThat(auditCount(fx.travelerId, "HIGH_CANCELLATION_ALERT")).isZero();
    }

    @Test
    @DisplayName("annuler un colis reporté reste possible même quand le trajet est déjà COMPLETED")
    void cancellingDeferredShoppingBidOnCompletedTrip() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        markDeferred(parcel.bidId());
        depart(trip);
        setTripStatus(trip, "COMPLETED");

        UUID paymentId = escrowPayment(parcel.bidId());

        mockMvc.perform(put("/bids/{id}/cancel", parcel.bidId()).with(asSender(parcel.sender().uid())))
                .andExpect(status().isOk());

        assertThat(bidRow(parcel.bidId()).get("status")).isEqualTo("CANCELLED");
        assertThat(feeRows(parcel.bidId())).isZero();
        assertRefundTriggered(paymentId, parcel.bidId());
        assertThat(tripStatus(trip)).as("la capacité rendue ne rouvre pas un trajet terminé").isEqualTo("COMPLETED");
        assertThat(events.stream(BidRejectedEvent.class).filter(e -> parcel.bidId().equals(e.getBidId())))
                .hasSize(1);
    }

    @Test
    @DisplayName("cancellingNonDeferredShoppingBidKeepsNormalFees : colis accepté pas reporté, barème habituel")
    void cancellingNonDeferredShoppingBidKeepsNormalFees() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        // Le départ se rapproche après la création (la date de livraison doit rester loin du départ à la création).
        jdbc.update("UPDATE announcements SET departure_at = now() + interval '36 hours', "
                + "departure_date = (now() + interval '36 hours')::date WHERE id = ?", trip.getId());

        mockMvc.perform(put("/bids/{id}/cancel", parcel.bidId()).with(asSender(parcel.sender().uid())))
                .andExpect(status().isOk());

        assertThat(bidRow(parcel.bidId()).get("status")).isEqualTo("CANCELLED");
        assertThat(feeRows(parcel.bidId())).as("la retenue habituelle s'applique").isEqualTo(1);
        assertThat(senderCancellations(parcel.sender().id())).as("un colis accepté pas reporté compte toujours")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("le voyageur qui se retire d'un achat accepté pas reporté compte toujours dans sa fiabilité")
    void travelerCancellingNonDeferredShoppingBidStillCounts() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");

        mockMvc.perform(put("/bids/{id}/cancel", parcel.bidId()).with(asTraveler(fx.travelerUid())))
                .andExpect(status().isOk());

        assertThat(travelerCancellations()).isEqualTo(1);
        assertThat(auditCount(parcel.bidId(), "BID_CANCELLED_BY_TRAVELER_COUNTED")).isEqualTo(1);
    }

    @Test
    @DisplayName("achat reporté par un départ que le voyageur a avancé (heure prévue à venir) : se retirer compte encore")
    void travelerCancellingADeferralCausedByAnEarlyStartStillCounts() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        // Un autre colis scanné en transit fait passer le trajet en cours avant l'heure : le report suit.
        setTripStatus(trip, "IN_PROGRESS");
        markDeferred(parcel.bidId());

        mockMvc.perform(put("/bids/{id}/cancel", parcel.bidId()).with(asTraveler(fx.travelerUid())))
                .andExpect(status().isOk());

        assertThat(travelerCancellations()).isEqualTo(1);
        assertThat(auditCount(parcel.bidId(), "BID_CANCELLED_BY_TRAVELER_COUNTED")).isEqualTo(1);
    }

    // ── Après la réception : l'expéditeur n'annule plus, le carton est signalé ──

    /** Réception conforme enregistrée : mise de côté ({@code RECEIVED_DEFERRED}) ou remise ({@code RECEIVED}). */
    private void receivedConform(UUID bidId, String state) {
        jdbc.update("""
                UPDATE shopping_parcels
                SET state = ?, received_at = now(), received_conform = true, received_weight_kg = 2.50,
                    received_photo_keys = ?, address_revealed_at = now(),
                    deferred_at = CASE WHEN ? THEN now() ELSE deferred_at END
                WHERE bid_id = ?
                """, state, "tracking/" + bidId + "/1_DEPART.jpg", "RECEIVED_DEFERRED".equals(state), bidId);
    }

    private Map<String, Object> strayRow(UUID bidId) {
        return jdbc.queryForMap("SELECT state, stray_arrival_at, received_at, deferred_at, received_photo_keys "
                + "FROM shopping_parcels WHERE bid_id = ?", bidId);
    }

    private long strayEvents(UUID bidId) {
        return events.stream(ShoppingStrayArrivalEvent.class).filter(e -> bidId.equals(e.bidId())).count();
    }

    private void awaitOneStrayAlert(UUID bidId) {
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("SELECT count(*) FROM admin_alerts WHERE type = ? AND resolved = false",
                        Long.class, "SHOPPING_STRAY_" + bidId)).isEqualTo(1));
    }

    /** Le carton est signalé une seule fois : la déclaration du voyageur répond alors « déjà déclaré ». */
    private void assertStrayFlaggedOnce(UUID bidId) throws Exception {
        Map<String, Object> row = strayRow(bidId);
        assertThat(row.get("stray_arrival_at")).as("carton signalé").isNotNull();
        assertThat(row.get("state")).as("fiche close avec le colis").isEqualTo("CLOSED");
        assertThat(row.get("received_at")).as("la réception reste dans la fiche").isNotNull();
        assertThat(row.get("received_photo_keys")).isNotNull();
        assertThat(strayEvents(bidId)).isEqualTo(1);
        awaitOneStrayAlert(bidId);

        mockMvc.perform(post("/bids/{id}/shopping/stray-arrival", bidId).with(asTraveler(fx.travelerUid()))
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("shopping-stray-already-declared"));
        assertThat(strayEvents(bidId)).as("une seule alerte").isEqualTo(1);
    }

    @Test
    @DisplayName("le voyageur annule un achat reçu et mis de côté : carton signalé une fois, support alerté, fiche close")
    void travelerCancellingReceivedDeferredParcelFlagsTheStrayCarton() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        receivedConform(parcel.bidId(), "RECEIVED_DEFERRED");
        depart(trip);
        setTripStatus(trip, "IN_PROGRESS");
        escrowPayment(parcel.bidId());

        mockMvc.perform(put("/bids/{id}/cancel", parcel.bidId()).with(asTraveler(fx.travelerUid())))
                .andExpect(status().isOk());

        assertThat(bidRow(parcel.bidId()).get("status")).isEqualTo("CANCELLED");
        assertStrayFlaggedOnce(parcel.bidId());
        assertThat(strayRow(parcel.bidId()).get("deferred_at")).as("le report reste dans la fiche").isNotNull();
    }

    /** Réception non conforme enregistrée : problème signalé, offre toujours acceptée. */
    private void problemReported(UUID bidId) {
        jdbc.update("""
                UPDATE shopping_parcels
                SET state = 'PROBLEM', received_at = now(), received_conform = false, received_weight_kg = 2.50,
                    received_photo_keys = ?, problem_reason = 'DAMAGED', address_revealed_at = now()
                WHERE bid_id = ?
                """, "tracking/" + bidId + "/1_DEPART.jpg", bidId);
    }

    private org.springframework.test.web.servlet.ResultActions refuse(UUID bidId) throws Exception {
        return mockMvc.perform(post("/bids/{id}/refuse-parcel", bidId).with(asTraveler(fx.travelerUid()))
                .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"Contenu interdit\"}"));
    }

    @Test
    @DisplayName("colis refusé après un problème signalé à la réception : carton signalé une fois, support alerté")
    void refusingAfterAProblemReportFlagsTheStrayCarton() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        problemReported(parcel.bidId());

        refuse(parcel.bidId()).andExpect(status().isOk());

        assertThat(bidRow(parcel.bidId()).get("status")).isEqualTo("PARCEL_REFUSED");
        assertStrayFlaggedOnce(parcel.bidId());
    }

    /**
     * Le refus d'un achat en ligne est la suite d'un problème signalé à la réception (conception, § 7 bis). Sans lui,
     * refuser serait un retrait gratuit qui échappe à la fiabilité du voyageur : jamais reçu, il annule le colis (compté) ;
     * reçu conforme, il annule après la remise (compté, procédure de retour).
     */
    @Test
    @DisplayName("refus d'un achat sans problème signalé (jamais reçu, reçu conforme) : 409, rien d'écrit, rien de compté")
    void refusingWithoutAProblemReportIs409() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel neverReceived = shoppingBid(trip, "ACCEPTED");
        Parcel setAside = shoppingBid(trip, "ACCEPTED");
        receivedConform(setAside.bidId(), "RECEIVED_DEFERRED");
        Parcel handedOver = shoppingBid(trip, "HANDED_OVER");
        receivedConform(handedOver.bidId(), "RECEIVED");

        for (Parcel p : List.of(neverReceived, setAside, handedOver)) {
            String before = String.valueOf(bidRow(p.bidId()).get("status"));

            refuse(p.bidId()).andExpect(status().isConflict())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("shopping-refusal-requires-problem"));

            assertThat(bidRow(p.bidId()).get("status")).isEqualTo(before);
            assertThat(auditCount(p.bidId(), "PARCEL_REFUSED")).isZero();
            assertThat(events.stream(com.yadony.api.matching.events.ParcelRefusedEvent.class)
                    .filter(e -> p.bidId().equals(e.getBidId()))).isEmpty();
            assertThat(strayRow(p.bidId()).get("stray_arrival_at")).isNull();
        }
        assertThat(travelerCancellations()).isZero();
    }

    /**
     * Le voyageur garde l'annulation après remise d'un achat reçu conforme : comptée dans sa fiabilité, procédure de
     * retour ouverte, carton signalé une seule fois (par {@code TripCancelledEvent}, que cette annulation publie par
     * colis). L'annulation d'un trajet entier ne passe pas ici : elle est refusée tant qu'un colis est engagé
     * (409 {@code trip-has-parcels}), un achat accepté compris.
     */
    @Test
    @DisplayName("le voyageur annule après la remise un achat reçu conforme : compté, retour ouvert, carton signalé une fois")
    void travelerCancellingAfterHandoverOfAReceivedParcelFlagsTheStrayCarton() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "HANDED_OVER");
        receivedConform(parcel.bidId(), "RECEIVED");
        escrowPayment(parcel.bidId());

        mockMvc.perform(post("/bids/{id}/cancel-after-handover", parcel.bidId()).with(asTraveler(fx.travelerUid())))
                .andExpect(status().isOk());

        assertThat(bidRow(parcel.bidId()).get("status")).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT return_code FROM bids WHERE id = ?", String.class, parcel.bidId()))
                .as("procédure de retour ouverte").isNotNull();
        assertThat(auditCount(parcel.bidId(), "BID_CANCELLED_AFTER_HANDOVER")).isEqualTo(1);
        assertThat(travelerCancellations()).as("le voyageur est compté").isEqualTo(1);
        assertStrayFlaggedOnce(parcel.bidId());
    }

    @Test
    @DisplayName("un achat jamais reçu, annulé : rien à signaler, la fiche est close")
    void cancellingANeverReceivedParcelOnlyClosesTheFile() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        markDeferred(parcel.bidId());

        mockMvc.perform(put("/bids/{id}/cancel", parcel.bidId()).with(asSender(parcel.sender().uid())))
                .andExpect(status().isOk());

        Map<String, Object> row = strayRow(parcel.bidId());
        assertThat(row.get("state")).isEqualTo("CLOSED");
        assertThat(row.get("stray_arrival_at")).isNull();
        assertThat(row.get("deferred_at")).as("le report reste dans la fiche").isNotNull();
        assertThat(strayEvents(parcel.bidId())).isZero();
    }

    @Test
    @DisplayName("livraison confirmée par le code de retrait : fiche close, réception gardée, aucun carton signalé")
    void deliveredShoppingParcelClosesTheFile() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "HANDED_OVER");
        receivedConform(parcel.bidId(), "RECEIVED");
        jdbc.update("UPDATE bids SET confirmation_code = '123456', confirmation_code_attempts = 0, "
                + "tracking_token = ?, tracking_number = ? WHERE id = ?", UUID.randomUUID().toString(),
                "DNY" + String.format("%09d", Math.floorMod(System.nanoTime(), 1_000_000_000L)), parcel.bidId());
        depart(trip);
        setTripStatus(trip, "IN_PROGRESS");

        mockMvc.perform(post("/tracking/{id}/confirm-delivery", parcel.bidId()).with(asTraveler(fx.travelerUid()))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"confirmationCode\":\"123456\"}"))
                .andExpect(status().isOk());

        assertThat(bidRow(parcel.bidId()).get("status")).isEqualTo("COMPLETED");
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(strayRow(parcel.bidId()).get("state")).isEqualTo("CLOSED"));
        Map<String, Object> row = strayRow(parcel.bidId());
        assertThat(row.get("received_at")).isNotNull();
        assertThat(row.get("received_photo_keys")).isNotNull();
        assertThat(row.get("stray_arrival_at")).as("un colis livré n'est pas un carton orphelin").isNull();
        assertThat(strayEvents(parcel.bidId())).isZero();
    }

    @Test
    @DisplayName("l'expéditeur ne peut plus annuler un achat reçu et remis au voyage : 409, rien d'écrit")
    void senderCannotCancelAfterConformReception() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        // Reçu avant le départ, pas encore remis (demande en cours sur le colis) : pas à quai, donc pas annulable.
        Parcel setAside = shoppingBid(trip, "ACCEPTED");
        receivedConform(setAside.bidId(), "RECEIVED");
        Parcel handedOver = shoppingBid(trip, "HANDED_OVER");
        receivedConform(handedOver.bidId(), "RECEIVED");

        mockMvc.perform(put("/bids/{id}/cancel", setAside.bidId()).with(asSender(setAside.sender().uid())))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("shopping-cancel-after-reception"));
        mockMvc.perform(put("/bids/{id}/cancel", handedOver.bidId()).with(asSender(handedOver.sender().uid())))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("shopping-cancel-after-reception"));
        mockMvc.perform(post("/bids/{id}/cancel-after-handover", handedOver.bidId())
                        .with(asSender(handedOver.sender().uid())))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("shopping-cancel-after-reception"));

        assertThat(bidRow(setAside.bidId()).get("status")).isEqualTo("ACCEPTED");
        assertThat(bidRow(handedOver.bidId()).get("status")).isEqualTo("HANDED_OVER");
        for (Parcel p : List.of(setAside, handedOver)) {
            assertThat(auditCount(p.bidId(), "BID_CANCELLED")).isZero();
            assertThat(auditCount(p.bidId(), "BID_CANCELLED_AFTER_HANDOVER")).isZero();
            assertThat(feeRows(p.bidId())).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM cancellations WHERE bid_id = ?", Long.class,
                    p.bidId())).isZero();
            assertThat(events.stream(BidRejectedEvent.class).filter(e -> p.bidId().equals(e.getBidId()))).isEmpty();
            assertThat(strayRow(p.bidId()).get("stray_arrival_at")).isNull();
        }
        assertThat(senderCancellations(setAside.sender().id())).isZero();
    }

    @Test
    @DisplayName("après un problème signalé (réception non conforme), l'expéditeur peut encore annuler")
    void senderCanStillCancelAfterAProblemReport() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        jdbc.update("UPDATE shopping_parcels SET state = 'PROBLEM', received_at = now(), received_conform = false, "
                + "problem_reason = 'DAMAGED', address_revealed_at = now() WHERE bid_id = ?", parcel.bidId());

        mockMvc.perform(put("/bids/{id}/cancel", parcel.bidId()).with(asSender(parcel.sender().uid())))
                .andExpect(status().isOk());

        assertThat(bidRow(parcel.bidId()).get("status")).isEqualTo("CANCELLED");
        assertThat(strayRow(parcel.bidId()).get("stray_arrival_at"))
                .as("l'objet reçu avec un problème est chez le voyageur : il est signalé").isNotNull();
    }

    // ── Fiabilité ────────────────────────────────────────────────────────────

    private int senderCancellations(UUID senderId) {
        return jdbc.queryForObject("SELECT sender_cancellation_count FROM users WHERE id = ?", Integer.class,
                senderId);
    }

    private int travelerCancellations() {
        return jdbc.queryForObject("SELECT cancellation_count FROM users WHERE id = ?", Integer.class,
                fx.travelerId);
    }

    private long auditCount(UUID entityId, String action) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE entity_id = ? AND action = ?", Long.class,
                entityId, action);
    }

    private static RequestPostProcessor asTraveler(String uid) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_TRAVELER"))));
    }
}
