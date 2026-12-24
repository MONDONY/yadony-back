package com.yadony.api.shopping;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.auth.FirebaseContactService;
import com.yadony.api.common.StorageService;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidNegotiationService;
import com.yadony.api.matching.dto.BidNegotiationCounterRequest;
import com.yadony.api.matching.events.BidCancelledByParticipantEvent;
import com.yadony.api.matching.events.BidRejectedEvent;
import com.yadony.api.payments.RefundProcessor;
import com.yadony.api.payments.StripeGateway;
import com.yadony.api.shopping.events.ShoppingDeferralExpiredEvent;
import com.yadony.api.shopping.events.ShoppingReminderEvent;
import com.yadony.api.shopping.events.ShoppingReplyOverdueEvent;
import com.yadony.api.shopping.events.ShoppingStrayArrivalEvent;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.yadony.api.shopping.ShoppingBidFixtures.proposal;
import static com.yadony.api.shopping.ShoppingBidFixtures.shopping;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Rappels avant le départ, remboursement d'un report de plus de soixante jours et carton arrivé après annulation
 * (PostgreSQL embarqué). Les tâches sont appelées à un instant fixé ({@code sendRemindersAt}, {@code
 * cancelExpiredDeferralsAt}) : leurs crons sont éteints dans les profils de test.
 */
@SpringBootTest
@ActiveProfiles({"e2e", "cancellation-fee"})
@AutoConfigureMockMvc
@RecordApplicationEvents
@TestPropertySource(properties = "yadony.shopping.enabled=true")
@DisplayName("Rappels, échéance du report et carton orphelin d'un colis achat en ligne (Postgres)")
class ShoppingSchedulerIT {

    private static final ZoneId PARIS = ZoneId.of("Europe/Paris");

    private static EmbeddedPostgres postgres;

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired BidNegotiationService bidNegotiationService;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired ShoppingScheduler scheduler;
    @Autowired ShoppingParcelRepository parcelRepository;
    @Autowired JdbcTemplate jdbc;
    @Autowired ApplicationEvents events;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;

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
        when(storage.storeImage(any(), any())).thenAnswer(call -> "tracking/test/1700000000_DEPART.jpg");
    }

    // ── Décor ────────────────────────────────────────────────────────────────

    private record Parcel(UUID bidId, ShoppingBidFixtures.Sender sender) {}

    private Parcel shoppingBid(AnnouncementEntity trip, String status) {
        return shoppingBid(trip, status, true);
    }

    /** {@code addressRevealed} faux : l'offre n'a jamais été acceptée ni payée, l'adresse n'a jamais été montrée. */
    private Parcel shoppingBid(AnnouncementEntity trip, String status, boolean addressRevealed) {
        ShoppingBidFixtures.Sender sender = fx.sender();
        UUID bidId = bidNegotiationService.propose(trip.getId(), sender.uid(),
                proposal("STRIPE", shopping(7), new BigDecimal("40")), new MockHttpServletRequest()).bidId();
        jdbc.update("""
                UPDATE shopping_parcels
                SET state = 'CONSENTED', consent_at = now(), reception_label = 'Chez moi',
                    reception_street = '12 rue des Lilas', reception_postal_code = '75019',
                    reception_city = 'Paris', reception_country = 'FR', reception_recipient_name = 'Fatou Sylla',
                    address_revealed_at = CASE WHEN ? THEN now() ELSE NULL END
                WHERE bid_id = ?
                """, addressRevealed, bidId);
        jdbc.update("UPDATE bids SET status = ?, awaiting_payment_expires_at = NULL WHERE id = ?", status, bidId);
        return new Parcel(bidId, sender);
    }

    /** Heure de départ exacte du trajet (date locale au fuseau du trajet cohérente). */
    private void departsAt(AnnouncementEntity trip, LocalDateTime departureUtc) {
        OffsetDateTime at = departureUtc.atOffset(ZoneOffset.UTC);
        jdbc.update("UPDATE announcements SET departure_at = ?, departure_date = ?, arrival_date = ? WHERE id = ?",
                at, at.atZoneSameInstant(PARIS).toLocalDate(), at.atZoneSameInstant(PARIS).toLocalDate().plusDays(1),
                trip.getId());
    }

    private void setTripStatus(AnnouncementEntity trip, String status) {
        jdbc.update("UPDATE announcements SET status = ? WHERE id = ?", status, trip.getId());
    }

    /**
     * Colis reporté il y a {@code days} jours à l'instant {@code now}. Les écarts de test se comptent en jours entiers :
     * Hibernate lit et écrit en UTC ({@code hibernate.jdbc.time_zone}) alors que le JDBC brut des décors suit le fuseau
     * de la JVM, d'où un décalage d'une heure sur un poste en heure de Paris.
     */
    private void deferred(UUID bidId, LocalDateTime now, long days, boolean received) {
        jdbc.update("""
                UPDATE shopping_parcels SET state = ?, deferred_at = ?, deferral_count = 1, received_at = ?
                WHERE bid_id = ?
                """, received ? "RECEIVED_DEFERRED" : "DEFERRED", now.minusDays(days).minusMinutes(1),
                received ? now.minusDays(days + 1) : null, bidId);
    }

    private UUID escrowPayment(UUID bidId) {
        UUID paymentId = UUID.randomUUID();
        jdbc.update("INSERT INTO payments (id, bid_id, stripe_payment_intent_id, amount, currency, commission_amount, "
                + "status, legacy_destination_charge, disputed, created_at, updated_at) "
                + "VALUES (?, ?, ?, 44.80, 'EUR', 3.60, 'ESCROW', false, false, NOW(), NOW())",
                paymentId, bidId, "pi_" + paymentId);
        doReturn(true).when(refundProcessor).processRefund(eq(paymentId), eq("PAYMENT_REFUNDED_BID_REJECTED"),
                eq(bidId), anyMap());
        return paymentId;
    }

    private String bidStatus(UUID bidId) {
        return jdbc.queryForObject("SELECT status FROM bids WHERE id = ?", String.class, bidId);
    }

    private Map<String, Object> parcelRow(UUID bidId) {
        return jdbc.queryForMap("SELECT state, reminder_d2_sent_at, reminder_d1_sent_at, stray_arrival_at, "
                + "stray_photo_keys, stray_comment FROM shopping_parcels WHERE bid_id = ?", bidId);
    }

    private long audits(UUID bidId, String action) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_log WHERE entity_id = ? AND action = ?", Long.class,
                bidId, action);
    }

    private List<ShoppingReminderEvent> reminders(UUID bidId) {
        return events.stream(ShoppingReminderEvent.class).filter(e -> bidId.equals(e.bidId())).toList();
    }

    private long strayEvents(UUID bidId) {
        return events.stream(ShoppingStrayArrivalEvent.class).filter(e -> bidId.equals(e.bidId())).count();
    }

    private static RequestPostProcessor as(String uid, String role) {
        return authentication(new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role))));
    }

    private static LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC).withNano(0);
    }

    // ── Relance de première réponse (lot 4) ──────────────────────────────────

    /** Demande envoyée maintenant, voyageur prêt à répondre (adresse donnée). */
    private Parcel openRequest(AnnouncementEntity trip) {
        return shoppingBid(trip, "NEGOTIATING", false);
    }

    private List<ShoppingReplyOverdueEvent> overdue(UUID bidId) {
        return events.stream(ShoppingReplyOverdueEvent.class).filter(e -> bidId.equals(e.bidId())).toList();
    }

    @Test
    @DisplayName("replyOverdueSentOnceToTheClient : 24 h sans réponse, une seule relance, discussion toujours ouverte")
    void replyOverdueSentOnceToTheClient() {
        AnnouncementEntity trip = fx.planeTrip(20);
        Parcel parcel = openRequest(trip);

        scheduler.remindOverdueRepliesAt(now().plusHours(23));
        assertThat(overdue(parcel.bidId())).as("avant 24 h, rien").isEmpty();

        scheduler.remindOverdueRepliesAt(now().plusHours(25));
        scheduler.remindOverdueRepliesAt(now().plusHours(26));

        assertThat(overdue(parcel.bidId())).singleElement().satisfies(event -> {
            assertThat(event.senderId()).isEqualTo(parcel.sender().id());
            assertThat(event.announcementId()).isEqualTo(trip.getId());
        });
        assertThat(bidStatus(parcel.bidId())).isEqualTo("NEGOTIATING");
    }

    @Test
    @DisplayName("replyOverdueSurvivesTheConsent : l'adresse donnée ensuite par le voyageur ne relance pas une 2e fois")
    void replyOverdueSurvivesTheConsent() {
        Parcel parcel = openRequest(fx.planeTrip(20));
        ShoppingParcelEntity stale = parcelRepository.findByBidId(parcel.bidId()).orElseThrow();

        scheduler.remindOverdueRepliesAt(now().plusHours(25));
        // Écriture de la fiche lue AVANT la relance : la date réservée ne doit pas être remise à zéro.
        stale.setReceptionLabel("Bureau");
        parcelRepository.saveAndFlush(stale);
        scheduler.remindOverdueRepliesAt(now().plusHours(26));

        assertThat(overdue(parcel.bidId())).hasSize(1);
    }

    @Test
    @DisplayName("noReplyOverdueOnceTheTravelerAnswered : contre-offre, accord ou refus, aucune relance")
    void noReplyOverdueOnceTheTravelerAnswered() {
        AnnouncementEntity trip = fx.planeTrip(20);
        Parcel countered = openRequest(trip);
        bidNegotiationService.counter(countered.bidId(), fx.travelerUid(),
                new BidNegotiationCounterRequest(new BigDecimal("60"), "Ma valise est presque pleine"));
        Parcel accepted = openRequest(trip);
        bidNegotiationService.accept(accepted.bidId(), fx.travelerUid());
        Parcel refused = openRequest(trip);
        bidNegotiationService.reject(refused.bidId(), fx.travelerUid());
        Parcel cancelled = openRequest(trip);
        bidNegotiationService.cancel(cancelled.bidId(), cancelled.sender().uid());

        scheduler.remindOverdueRepliesAt(now().plusHours(30));

        for (Parcel parcel : List.of(countered, accepted, refused, cancelled)) {
            assertThat(overdue(parcel.bidId())).as(bidStatus(parcel.bidId())).isEmpty();
        }
    }

    @Test
    @DisplayName("replyOverdueClaimIsLostToAnAnswer : accord donné entre la lecture et la réservation, rien à envoyer")
    void replyOverdueClaimIsLostToAnAnswer() {
        AnnouncementEntity trip = fx.planeTrip(20);
        Parcel open = openRequest(trip);
        Parcel accepted = openRequest(trip);
        bidNegotiationService.accept(accepted.bidId(), fx.travelerUid());

        assertThat(claim(accepted)).isZero();
        assertThat(claim(open)).isOne();
        assertThat(claim(open)).isZero();
    }

    private int claim(Parcel parcel) {
        UUID id = parcelRepository.findByBidId(parcel.bidId()).orElseThrow().getId();
        return new org.springframework.transaction.support.TransactionTemplate(transactions)
                .execute(tx -> parcelRepository.claimReplyOverdue(id, now()));
    }

    @Test
    @DisplayName("lateAgreementStillValid : relancé à 25 h, le voyageur accepte à la 30e heure")
    void lateAgreementStillValid() {
        Parcel parcel = openRequest(fx.planeTrip(20));
        scheduler.remindOverdueRepliesAt(now().plusHours(25));

        bidNegotiationService.accept(parcel.bidId(), fx.travelerUid());

        assertThat(bidStatus(parcel.bidId())).isEqualTo("AWAITING_PAYMENT");
    }

    @Test
    @DisplayName("noReplyOverdueOnceTheTripIsGone : trajet annulé ou parti, rien à attendre")
    void noReplyOverdueOnceTheTripIsGone() {
        AnnouncementEntity cancelledTrip = fx.planeTrip(20);
        Parcel onCancelled = openRequest(cancelledTrip);
        setTripStatus(cancelledTrip, "CANCELLED");
        AnnouncementEntity goneTrip = fx.planeTrip(20);
        Parcel onGone = openRequest(goneTrip);
        departsAt(goneTrip, now().plusHours(2));

        scheduler.remindOverdueRepliesAt(now().plusHours(25));

        assertThat(overdue(onCancelled.bidId())).isEmpty();
        assertThat(overdue(onGone.bidId())).isEmpty();
    }

    @Test
    @DisplayName("threadServesTheReplyTimeAndTheLastOrderDay : heure au client seul, tant que le voyageur n'a pas répondu")
    void threadServesTheReplyTimeAndTheLastOrderDay() {
        AnnouncementEntity trip = fx.planeTrip(20);
        Parcel parcel = openRequest(trip);

        var client = bidNegotiationService.thread(parcel.bidId(), parcel.sender().uid());
        var traveler = bidNegotiationService.thread(parcel.bidId(), fx.travelerUid());

        assertThat(client.shoppingReplyDueAt()).isBetween(now().plusHours(24).minusMinutes(5),
                now().plusHours(24).plusMinutes(1));
        assertThat(traveler.shoppingReplyDueAt()).isNull();
        // Zara : 7 jours au plus, 2 jours de marge.
        assertThat(client.shoppingOrderBefore()).isEqualTo(trip.getDepartureDate().minusDays(9));

        bidNegotiationService.counter(parcel.bidId(), fx.travelerUid(),
                new BidNegotiationCounterRequest(new BigDecimal("60"), "Il me reste peu de place"));
        assertThat(bidNegotiationService.thread(parcel.bidId(), parcel.sender().uid()).shoppingReplyDueAt())
                .as("il a répondu").isNull();
        bidNegotiationService.counter(parcel.bidId(), parcel.sender().uid(),
                new BidNegotiationCounterRequest(new BigDecimal("55"), "Et à 55 ?"));
        assertThat(bidNegotiationService.thread(parcel.bidId(), parcel.sender().uid()).shoppingReplyDueAt())
                .as("la balle revient chez lui, il a déjà répondu une fois").isNull();
    }

    // ── Rappels J-2 et J-1 ───────────────────────────────────────────────────

    @Test
    @DisplayName("d2ReminderSentOnceToBoth : à moins de 48 h du départ, un rappel J-2 pour les deux, une seule fois")
    void d2ReminderSentOnceToBoth() {
        LocalDateTime now = now();
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        departsAt(trip, now.plusHours(40));

        scheduler.sendRemindersAt(now);
        scheduler.sendRemindersAt(now.plusMinutes(30));

        assertThat(reminders(parcel.bidId())).singleElement().satisfies(event -> {
            assertThat(event.daysBefore()).isEqualTo(2);
            assertThat(event.senderId()).isEqualTo(parcel.sender().id());
            assertThat(event.travelerId()).isEqualTo(fx.travelerId);
            assertThat(event.announcementId()).isEqualTo(trip.getId());
        });
        Map<String, Object> row = parcelRow(parcel.bidId());
        assertThat(row.get("reminder_d2_sent_at")).isNotNull();
        assertThat(row.get("reminder_d1_sent_at")).isNull();
    }

    @Test
    @DisplayName("tooEarlyNoReminder : à plus de 48 h du départ, rien")
    void tooEarlyNoReminder() {
        LocalDateTime now = now();
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        departsAt(trip, now.plusHours(49));

        scheduler.sendRemindersAt(now);

        assertThat(reminders(parcel.bidId())).isEmpty();
        assertThat(parcelRow(parcel.bidId()).get("reminder_d2_sent_at")).isNull();
    }

    @Test
    @DisplayName("d1ReminderSentOnce : le rappel J-1 suit le J-2, une seule fois")
    void d1ReminderSentOnce() {
        LocalDateTime now = now();
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        departsAt(trip, now.plusHours(40));

        scheduler.sendRemindersAt(now);
        scheduler.sendRemindersAt(now.plusHours(20));
        scheduler.sendRemindersAt(now.plusHours(21));

        assertThat(reminders(parcel.bidId())).extracting(ShoppingReminderEvent::daysBefore)
                .containsExactly(2, 1);
        Map<String, Object> row = parcelRow(parcel.bidId());
        assertThat(row.get("reminder_d2_sent_at")).isNotNull();
        assertThat(row.get("reminder_d1_sent_at")).isNotNull();
    }

    @Test
    @DisplayName("firstRunInsideLast24HoursSendsOnlyD1 : J-1 seul, J-2 marqué envoyé pour ne jamais partir en retard")
    void firstRunInsideLast24HoursSendsOnlyD1() {
        LocalDateTime now = now();
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        departsAt(trip, now.plusHours(20));

        scheduler.sendRemindersAt(now);
        scheduler.sendRemindersAt(now.plusHours(1));

        assertThat(reminders(parcel.bidId())).extracting(ShoppingReminderEvent::daysBefore).containsExactly(1);
        Map<String, Object> row = parcelRow(parcel.bidId());
        assertThat(row.get("reminder_d2_sent_at")).isNotNull();
        assertThat(row.get("reminder_d1_sent_at")).isNotNull();
    }

    @Test
    @DisplayName("noReminderOnceReceived : colis reçu, reporté, annulé, trajet parti ou colis ordinaire : aucun rappel")
    void noReminderOnceReceived() {
        LocalDateTime now = now();
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel received = shoppingBid(trip, "ACCEPTED");
        Parcel deferred = shoppingBid(trip, "ACCEPTED");
        Parcel cancelled = shoppingBid(trip, "CANCELLED");
        jdbc.update("UPDATE shopping_parcels SET state = 'RECEIVED', received_at = ? WHERE bid_id = ?",
                now.minusHours(2), received.bidId());
        deferred(deferred.bidId(), now, 0, false);
        departsAt(trip, now.plusHours(30));

        scheduler.sendRemindersAt(now);

        assertThat(reminders(received.bidId())).isEmpty();
        assertThat(reminders(deferred.bidId())).isEmpty();
        assertThat(reminders(cancelled.bidId())).isEmpty();

        AnnouncementEntity started = fx.planeTrip(10);
        Parcel onStartedTrip = shoppingBid(started, "ACCEPTED");
        departsAt(started, now.plusHours(30));
        setTripStatus(started, "IN_PROGRESS");

        scheduler.sendRemindersAt(now);

        assertThat(reminders(onStartedTrip.bidId())).isEmpty();
    }

    @Test
    @DisplayName("receivedBetweenTwoRunsStopsTheD1 : la réception entre J-2 et J-1 coupe le rappel J-1")
    void receivedBetweenTwoRunsStopsTheD1() {
        LocalDateTime now = now();
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        departsAt(trip, now.plusHours(40));

        scheduler.sendRemindersAt(now);
        jdbc.update("UPDATE shopping_parcels SET state = 'RECEIVED', received_at = ? WHERE bid_id = ?",
                now.plusHours(2), parcel.bidId());
        scheduler.sendRemindersAt(now.plusHours(20));

        assertThat(reminders(parcel.bidId())).extracting(ShoppingReminderEvent::daysBefore).containsExactly(2);
    }

    // ── Échéance du report ───────────────────────────────────────────────────

    @Test
    @DisplayName("deferralOlderThan60DaysIsCancelledAndRefunded : annulation système, remboursement, audit sans acteur, sans frais")
    void deferralOlderThan60DaysIsCancelledAndRefunded() {
        LocalDateTime now = now();
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        deferred(parcel.bidId(), now, 61, false);
        UUID paymentId = escrowPayment(parcel.bidId());

        scheduler.cancelExpiredDeferralsAt(now);

        assertThat(bidStatus(parcel.bidId())).isEqualTo("CANCELLED");
        verify(refundProcessor, timeout(10_000)).processRefund(eq(paymentId), eq("PAYMENT_REFUNDED_BID_REJECTED"),
                eq(parcel.bidId()), anyMap());
        assertThat(audits(parcel.bidId(), "SHOPPING_DEFERRAL_EXPIRED")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT actor_id FROM audit_log WHERE entity_id = ? AND action = "
                + "'SHOPPING_DEFERRAL_EXPIRED'", UUID.class, parcel.bidId())).isNull();
        assertThat(events.stream(ShoppingDeferralExpiredEvent.class)
                .filter(e -> parcel.bidId().equals(e.bidId())).toList()).singleElement().satisfies(event -> {
            assertThat(event.senderId()).isEqualTo(parcel.sender().id());
            assertThat(event.travelerId()).isEqualTo(fx.travelerId);
        });
        assertThat(events.stream(BidRejectedEvent.class).filter(e -> parcel.bidId().equals(e.getBidId())).toList())
                .singleElement().satisfies(event -> {
                    assertThat(event.getReason()).isEqualTo(BidRejectedEvent.REASON_SHOPPING_DEFERRAL_EXPIRED);
                    assertThat(event.isRematchEligible()).isFalse();
                });
        assertThat(events.stream(BidCancelledByParticipantEvent.class)
                .filter(e -> parcel.bidId().equals(e.bidId())).count())
                .as("aucune fiabilité ni retenue : ce n'est l'annulation de personne").isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM cancellation_fees WHERE bid_id = ?", Long.class,
                parcel.bidId())).isZero();
        assertThat(strayEvents(parcel.bidId())).as("rien n'a été reçu par le voyageur").isZero();

        scheduler.cancelExpiredDeferralsAt(now.plusHours(1));

        assertThat(audits(parcel.bidId(), "SHOPPING_DEFERRAL_EXPIRED")).as("idempotent").isEqualTo(1);
        assertThat(events.stream(ShoppingDeferralExpiredEvent.class)
                .filter(e -> parcel.bidId().equals(e.bidId())).count()).isEqualTo(1);
    }

    @Test
    @DisplayName("deferralOf59DaysIsKept : un report de moins de soixante jours n'est pas touché")
    void deferralOf59DaysIsKept() {
        LocalDateTime now = now();
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        deferred(parcel.bidId(), now, 59, false);

        scheduler.cancelExpiredDeferralsAt(now);

        assertThat(bidStatus(parcel.bidId())).isEqualTo("ACCEPTED");
        assertThat(audits(parcel.bidId(), "SHOPPING_DEFERRAL_EXPIRED")).isZero();
        assertThat(events.stream(ShoppingDeferralExpiredEvent.class)
                .filter(e -> parcel.bidId().equals(e.bidId())).count()).isZero();
    }

    /**
     * Pose {@code deferred_at} à l'instant exact voulu, par Hibernate (UTC) : le JDBC brut suit le fuseau de la JVM et
     * décalerait d'une heure une frontière que ces tests veulent à la seconde.
     */
    private void deferredAt(UUID bidId, LocalDateTime at) {
        ShoppingParcelEntity parcel = parcelRepository.findByBidId(bidId).orElseThrow();
        parcel.setState(ShoppingParcelState.DEFERRED);
        parcel.setDeferredAt(at);
        parcel.setDeferralCount(1);
        parcelRepository.saveAndFlush(parcel);
    }

    @Test
    @DisplayName("deferralOneSecondYoungerThanTheLimitIsKept : à soixante jours moins une seconde, le colis reste")
    void deferralOneSecondYoungerThanTheLimitIsKept() {
        LocalDateTime now = now();
        Parcel parcel = shoppingBid(fx.planeTrip(10), "ACCEPTED");
        deferredAt(parcel.bidId(), now.minusDays(60).plusSeconds(1));

        scheduler.cancelExpiredDeferralsAt(now);

        assertThat(bidStatus(parcel.bidId())).isEqualTo("ACCEPTED");
        assertThat(audits(parcel.bidId(), "SHOPPING_DEFERRAL_EXPIRED")).isZero();
    }

    @Test
    @DisplayName("deferralExactlyAtTheLimitIsKept : à l'instant exact des soixante jours, le colis reste (borne stricte)")
    void deferralExactlyAtTheLimitIsKept() {
        LocalDateTime now = now();
        Parcel parcel = shoppingBid(fx.planeTrip(10), "ACCEPTED");
        deferredAt(parcel.bidId(), now.minusDays(60));

        scheduler.cancelExpiredDeferralsAt(now);

        assertThat(bidStatus(parcel.bidId())).isEqualTo("ACCEPTED");
    }

    @Test
    @DisplayName("deferralOneSecondOlderThanTheLimitIsCancelled : à soixante jours plus une seconde, le colis est annulé")
    void deferralOneSecondOlderThanTheLimitIsCancelled() {
        LocalDateTime now = now();
        Parcel parcel = shoppingBid(fx.planeTrip(10), "ACCEPTED");
        deferredAt(parcel.bidId(), now.minusDays(60).minusSeconds(1));

        scheduler.cancelExpiredDeferralsAt(now);

        assertThat(bidStatus(parcel.bidId())).isEqualTo("CANCELLED");
        assertThat(audits(parcel.bidId(), "SHOPPING_DEFERRAL_EXPIRED")).isEqualTo(1);
    }

    @Test
    @DisplayName("notDeferredOrAlreadyCancelledIsLeftAlone : un colis non reporté ou déjà clos n'est pas annulé")
    void notDeferredOrAlreadyCancelledIsLeftAlone() {
        LocalDateTime now = now();
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel plain = shoppingBid(trip, "ACCEPTED");
        Parcel alreadyCancelled = shoppingBid(trip, "CANCELLED");
        jdbc.update("UPDATE shopping_parcels SET created_at = ? WHERE bid_id = ?", now.minusDays(90), plain.bidId());
        deferred(alreadyCancelled.bidId(), now, 90, false);

        scheduler.cancelExpiredDeferralsAt(now);

        assertThat(bidStatus(plain.bidId())).isEqualTo("ACCEPTED");
        assertThat(audits(alreadyCancelled.bidId(), "SHOPPING_DEFERRAL_EXPIRED")).isZero();
    }

    @Test
    @DisplayName("expiredDeferralAlreadyReceivedRaisesStrayAlert : un objet à rendre lève l'événement et l'alerte du support")
    void expiredDeferralAlreadyReceivedRaisesStrayAlert() {
        LocalDateTime now = now();
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");
        deferred(parcel.bidId(), now, 62, true);

        scheduler.cancelExpiredDeferralsAt(now);

        assertThat(bidStatus(parcel.bidId())).isEqualTo("CANCELLED");
        assertThat(events.stream(ShoppingStrayArrivalEvent.class).filter(e -> parcel.bidId().equals(e.bidId()))
                .toList()).singleElement().satisfies(event -> {
            assertThat(event.senderId()).isEqualTo(parcel.sender().id());
            assertThat(event.travelerId()).isEqualTo(fx.travelerId);
        });
        assertThat(parcelRow(parcel.bidId()).get("stray_arrival_at")).isNotNull();
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(jdbc.queryForObject("SELECT count(*) FROM admin_alerts WHERE type = ? AND resolved = false",
                        Long.class, "SHOPPING_STRAY_" + parcel.bidId())).isEqualTo(1));

        scheduler.cancelExpiredDeferralsAt(now.plusHours(1));

        assertThat(strayEvents(parcel.bidId())).as("idempotent").isEqualTo(1);
    }

    // ── Carton arrivé après l'annulation ─────────────────────────────────────

    private String strayBody(UUID bidId, String comment, String... keys) throws Exception {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("photoKeys", java.util.Arrays.stream(keys).map(k -> "tracking/" + bidId + "/" + k).toList());
        body.put("comment", comment);
        return objectMapper.writeValueAsString(body);
    }

    @Test
    @DisplayName("strayArrivalOnCancelledBid : le voyageur déclare le carton, l'expéditeur est prévenu, une seule déclaration")
    void strayArrivalOnCancelledBid() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "CANCELLED");

        mockMvc.perform(post("/bids/{id}/shopping/stray-arrival", parcel.bidId())
                        .with(as(fx.travelerUid(), "TRAVELER")).contentType(MediaType.APPLICATION_JSON)
                        .content(strayBody(parcel.bidId(), "Un carton est arrivé", "1_a.jpg", "2_b.jpg")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(parcel.bidId().toString()))
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        Map<String, Object> row = parcelRow(parcel.bidId());
        assertThat(row.get("stray_arrival_at")).isNotNull();
        assertThat(row.get("stray_photo_keys")).isEqualTo(
                "tracking/" + parcel.bidId() + "/1_a.jpg,tracking/" + parcel.bidId() + "/2_b.jpg");
        assertThat(row.get("stray_comment")).isEqualTo("Un carton est arrivé");
        assertThat(audits(parcel.bidId(), "SHOPPING_STRAY_ARRIVAL")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT payload::text FROM audit_log WHERE entity_id = ? AND action = "
                + "'SHOPPING_STRAY_ARRIVAL'", String.class, parcel.bidId()))
                .doesNotContain("Un carton est arrivé").doesNotContain("Lilas").doesNotContain("Fatou");
        assertThat(events.stream(ShoppingStrayArrivalEvent.class).filter(e -> parcel.bidId().equals(e.bidId()))
                .toList()).singleElement().satisfies(event -> {
            assertThat(event.senderId()).isEqualTo(parcel.sender().id());
            assertThat(event.travelerId()).isEqualTo(fx.travelerId);
        });

        mockMvc.perform(post("/bids/{id}/shopping/stray-arrival", parcel.bidId())
                        .with(as(fx.travelerUid(), "TRAVELER")).contentType(MediaType.APPLICATION_JSON)
                        .content(strayBody(parcel.bidId(), null)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("shopping-stray-already-declared"));
        assertThat(strayEvents(parcel.bidId())).isEqualTo(1);
    }

    @Test
    @DisplayName("strayArrivalOnRefusedBidWithoutPhotos : colis refusé, sans photo ni commentaire, accepté")
    void strayArrivalOnRefusedBidWithoutPhotos() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "PARCEL_REFUSED");

        mockMvc.perform(post("/bids/{id}/shopping/stray-arrival", parcel.bidId())
                        .with(as(fx.travelerUid(), "TRAVELER")).contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk());

        Map<String, Object> row = parcelRow(parcel.bidId());
        assertThat(row.get("stray_arrival_at")).isNotNull();
        assertThat(row.get("stray_photo_keys")).isNull();
        assertThat(strayEvents(parcel.bidId())).isEqualTo(1);
    }

    @Test
    @DisplayName("strayArrivalOnActiveBidIs409 : un colis encore accepté ne déclare aucun carton orphelin")
    void strayArrivalOnActiveBidIs409() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "ACCEPTED");

        mockMvc.perform(post("/bids/{id}/shopping/stray-arrival", parcel.bidId())
                        .with(as(fx.travelerUid(), "TRAVELER")).contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("shopping-stray-not-allowed"));

        assertThat(parcelRow(parcel.bidId()).get("stray_arrival_at")).isNull();
        assertThat(strayEvents(parcel.bidId())).isZero();
    }

    @Test
    @DisplayName("strayArrivalOnStandardBidIs409 : un colis ordinaire n'a pas de carton orphelin (409, pas 404)")
    void strayArrivalOnStandardBidIs409() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        ShoppingBidFixtures.Sender sender = fx.sender();
        UUID bidId = bidNegotiationService.propose(trip.getId(), sender.uid(),
                proposal("STRIPE", null, null), new MockHttpServletRequest()).bidId();
        jdbc.update("UPDATE bids SET status = 'CANCELLED', awaiting_payment_expires_at = NULL WHERE id = ?", bidId);

        mockMvc.perform(post("/bids/{id}/shopping/stray-arrival", bidId)
                        .with(as(fx.travelerUid(), "TRAVELER")).contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("shopping-stray-not-allowed"));

        assertThat(audits(bidId, "SHOPPING_STRAY_ARRIVAL")).isZero();
        assertThat(strayEvents(bidId)).isZero();
    }

    @Test
    @DisplayName("strayArrivalOnNeverAcceptedBidIs409 : annulé en négociation, adresse jamais montrée : aucun carton légitime")
    void strayArrivalOnNeverAcceptedBidIs409() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "NEGOTIATING", false);
        jdbc.update("UPDATE bids SET status = 'CANCELLED' WHERE id = ?", parcel.bidId());

        mockMvc.perform(post("/bids/{id}/shopping/stray-arrival", parcel.bidId())
                        .with(as(fx.travelerUid(), "TRAVELER")).contentType(MediaType.APPLICATION_JSON)
                        .content(strayBody(parcel.bidId(), "Un carton", "1_a.jpg")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("shopping-stray-not-allowed"));

        Map<String, Object> row = parcelRow(parcel.bidId());
        assertThat(row.get("stray_arrival_at")).isNull();
        assertThat(row.get("stray_photo_keys")).isNull();
        assertThat(row.get("stray_comment")).isNull();
        assertThat(audits(parcel.bidId(), "SHOPPING_STRAY_ARRIVAL")).isZero();
        assertThat(strayEvents(parcel.bidId())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM admin_alerts WHERE type = ?", Long.class,
                "SHOPPING_STRAY_" + parcel.bidId())).as("aucune alerte au support").isZero();
    }

    @Test
    @DisplayName("strayArrivalBySenderIs403 : seul le voyageur du trajet déclare")
    void strayArrivalBySenderIs403() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "CANCELLED");

        mockMvc.perform(post("/bids/{id}/shopping/stray-arrival", parcel.bidId())
                        .with(as(parcel.sender().uid(), "TRAVELER")).contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isForbidden());

        assertThat(parcelRow(parcel.bidId()).get("stray_arrival_at")).isNull();
    }

    @Test
    @DisplayName("strayArrivalRejectsForeignOrTooManyPhotos : clé d'un autre colis ou plus de quatre photos : 422")
    void strayArrivalRejectsForeignOrTooManyPhotos() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "CANCELLED");

        mockMvc.perform(post("/bids/{id}/shopping/stray-arrival", parcel.bidId())
                        .with(as(fx.travelerUid(), "TRAVELER")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"photoKeys\":[\"tracking/" + UUID.randomUUID() + "/1.jpg\"]}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("invalid-photo-url"));
        mockMvc.perform(post("/bids/{id}/shopping/stray-arrival", parcel.bidId())
                        .with(as(fx.travelerUid(), "TRAVELER")).contentType(MediaType.APPLICATION_JSON)
                        .content(strayBody(parcel.bidId(), null, "1.jpg", "2.jpg", "3.jpg", "4.jpg", "5.jpg")))
                .andExpect(status().isUnprocessableEntity());

        assertThat(parcelRow(parcel.bidId()).get("stray_arrival_at")).isNull();
    }

    @Test
    @DisplayName("trackingUploadStaysOpenOnCancelledBid : la politique d'envoi de photo ne regarde pas le statut du colis")
    void trackingUploadStaysOpenOnCancelledBid() throws Exception {
        AnnouncementEntity trip = fx.planeTrip(10);
        Parcel parcel = shoppingBid(trip, "CANCELLED");

        mockMvc.perform(multipart("/storage/upload/tracking")
                        .file(new MockMultipartFile("file", "carton.jpg", "image/jpeg", new byte[] {1, 2, 3}))
                        .param("bidId", parcel.bidId().toString())
                        .with(as(fx.travelerUid(), "TRAVELER")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.key").exists());
    }
}
