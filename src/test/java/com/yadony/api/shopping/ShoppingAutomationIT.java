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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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
    @DisplayName("cancellingDeferredShoppingBidIsFreeAndRefunds : trajet parti, annulation sans frais, remboursement lancé")
    void cancellingDeferredShoppingBidIsFreeAndRefunds() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        markDeferred(parcel.bidId());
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
    }
}
