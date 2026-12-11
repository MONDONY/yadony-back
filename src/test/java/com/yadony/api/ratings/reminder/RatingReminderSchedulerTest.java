package com.yadony.api.ratings.reminder;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.notifications.NotificationDispatcher;
import com.yadony.api.ratings.RatingRaterRole;
import com.yadony.api.ratings.RatingRequestEntity;
import com.yadony.api.ratings.RatingRequestRepository;
import com.yadony.api.ratings.RatingRequestStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Rappels d'avis J+1 et J+3, sur la base réelle (H2) et une horloge fixe. La base est partagée avec les autres
 * tests : chaque vérification porte sur les comptes créés par le test.
 */
@SpringBootTest
@ActiveProfiles("test")
class RatingReminderSchedulerTest {

    /** 12 h à Paris : dans la plage d'envoi. */
    private static final Instant NOON = Instant.parse("2026-12-10T11:00:00Z");

    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired RatingRequestRepository requestRepository;
    @Autowired BlockVisibility blockVisibility;
    @Autowired AuditService auditService;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;

    private NotificationDispatcher dispatcher;
    private LocalDateTime now;

    @BeforeEach
    void setUp() {
        dispatcher = mock(NotificationDispatcher.class);
        when(dispatcher.messagesFor(any())).thenReturn(TestMessages.fr());
        now = utc(NOON);
    }

    @Test
    void disabled_sendsNothing() {
        UserEntity rater = user("Awa");
        RatingRequestEntity r = request(rater, user("Moussa"), now.minusDays(2));

        scheduler(NOON, false).run();

        verifyNoInteractions(dispatcher);
        assertThat(reload(r).getReminderCount()).isZero();
    }

    @Test
    void day1_sendsOneGroupedPush_forTwoRequests() {
        UserEntity rater = user("Awa");
        RatingRequestEntity first = request(rater, user("Moussa"), now.minusHours(30));
        RatingRequestEntity second = request(rater, user("Fatou"), now.minusHours(25));

        scheduler(NOON, true).run();

        Push push = onlyPush(rater);
        assertThat(push.title()).isEqualTo("2 avis à donner");
        assertThat(push.body()).isEqualTo("Moussa et Fatou attendent votre avis.");
        assertThat(push.data()).containsEntry("type", "RATING_REMINDER");
        for (RatingRequestEntity r : List.of(first, second)) {
            assertThat(reload(r).getReminderCount()).isEqualTo((short) 1);
            assertThat(reload(r).getLastReminderAt()).isEqualTo(now);
        }
        assertThat(audits(rater)).isEqualTo(1);
    }

    @Test
    void threePeople_namesTheOldestAndCountsTheOthers() {
        UserEntity rater = user("Awa");
        request(rater, user("Moussa"), now.minusHours(40));
        request(rater, user("Fatou"), now.minusHours(30));
        request(rater, user("Ibrahim"), now.minusHours(26));

        scheduler(NOON, true).run();

        Push push = onlyPush(rater);
        assertThat(push.title()).isEqualTo("3 avis à donner");
        assertThat(push.body()).isEqualTo("Moussa et 2 autres attendent votre avis.");
    }

    @Test
    void samePersonOnTwoTrips_isNamedOnce() {
        UserEntity rater = user("Awa");
        UserEntity other = user("Moussa");
        request(rater, other, now.minusHours(40));
        request(rater, other, now.minusHours(30));

        scheduler(NOON, true).run();

        assertThat(onlyPush(rater).body()).isEqualTo("Moussa attend vos avis sur 2 trajets.");
    }

    @Test
    void singleRequest_tellsTheDaysLeft() {
        UserEntity rater = user("Awa");
        request(rater, user("Moussa"), now.minusDays(1));

        scheduler(NOON, true).run();

        Push push = onlyPush(rater);
        assertThat(push.title()).isEqualTo("Votre avis compte");
        assertThat(push.body()).isEqualTo("Notez Moussa : il vous reste 13 jours.");
    }

    @Test
    void lessThanADayAfterDelivery_nothing() {
        UserEntity rater = user("Awa");
        RatingRequestEntity r = request(rater, user("Moussa"), now.minusHours(23));

        scheduler(NOON, true).run();

        assertNoPush(rater);
        assertThat(reload(r).getReminderCount()).isZero();
    }

    @Test
    void day3_secondReminder() {
        UserEntity rater = user("Awa");
        RatingRequestEntity r = request(rater, user("Moussa"), now.minusDays(1));
        scheduler(NOON, true).run();

        scheduler(NOON.plus(Duration.ofDays(1)), true).run(); // J+2 : trop tôt
        assertThat(reload(r).getReminderCount()).isEqualTo((short) 1);

        scheduler(NOON.plus(Duration.ofDays(2)), true).run(); // J+3

        assertThat(reload(r).getReminderCount()).isEqualTo((short) 2);
        verify(dispatcher, times(2)).notifyUser(eq(rater.getId()), anyString(), anyString(), anyMap());
    }

    @Test
    void afterTwo_noMore() {
        UserEntity rater = user("Awa");
        RatingRequestEntity r = request(rater, user("Moussa"), now.minusDays(5));
        r.setReminderCount((short) 2);
        r.setLastReminderAt(now.minusDays(2));
        requestRepository.saveAndFlush(r);

        scheduler(NOON, true).run();

        assertNoPush(rater);
        assertThat(reload(r).getReminderCount()).isEqualTo((short) 2);
    }

    /** Interrupteur allumé tard : les deux échéances sont passées, les rappels restent espacés de deux jours. */
    @Test
    void lateActivation_doesNotSendBothRemindersInARow() {
        UserEntity rater = user("Awa");
        RatingRequestEntity r = request(rater, user("Moussa"), now.minusDays(6));

        scheduler(NOON, true).run();
        scheduler(NOON.plus(Duration.ofHours(1)), true).run();

        assertThat(reload(r).getReminderCount()).isEqualTo((short) 1);
        verify(dispatcher, times(1)).notifyUser(eq(rater.getId()), anyString(), anyString(), anyMap());
    }

    @Test
    void onHold_skipped() {
        UserEntity rater = user("Awa");
        RatingRequestEntity r = request(rater, user("Moussa"), now.minusDays(2));
        r.setOnHold(true);
        requestRepository.saveAndFlush(r);

        scheduler(NOON, true).run();

        assertNoPush(rater);
        assertThat(reload(r).getReminderCount()).isZero();
    }

    @Test
    void doneOrExpired_skipped() {
        UserEntity rater = user("Awa");
        RatingRequestEntity done = request(rater, user("Moussa"), now.minusDays(2));
        done.setStatus(RatingRequestStatus.DONE);
        requestRepository.saveAndFlush(done);
        request(rater, user("Fatou"), now.minusDays(15));

        scheduler(NOON, true).run();

        assertNoPush(rater);
    }

    @Test
    void outsideLocalWindow_deferred() {
        UserEntity rater = user("Awa");
        RatingRequestEntity r = request(rater, user("Moussa"), now.minusDays(2));

        scheduler(Instant.parse("2026-12-10T04:00:00Z"), true).run(); // 5 h à Paris

        assertNoPush(rater);
        assertThat(reload(r).getReminderCount()).isZero();

        scheduler(NOON, true).run();

        assertThat(reload(r).getReminderCount()).isEqualTo((short) 1);
    }

    @Test
    void secondRunSameHour_noDuplicate() {
        UserEntity rater = user("Awa");
        request(rater, user("Moussa"), now.minusDays(2));

        scheduler(NOON, true).run();
        scheduler(NOON.plus(Duration.ofMinutes(10)), true).run();

        verify(dispatcher, times(1)).notifyUser(eq(rater.getId()), anyString(), anyString(), anyMap());
    }

    @Test
    void twoRequestsDueAtDifferentHours_sameDay_onePush() {
        UserEntity rater = user("Awa");
        RatingRequestEntity due = request(rater, user("Moussa"), now.minusHours(25));
        RatingRequestEntity dueInFourHours = request(rater, user("Fatou"), now.minusHours(20));

        scheduler(NOON, true).run();
        scheduler(NOON.plus(Duration.ofHours(5)), true).run();

        assertThat(onlyPush(rater).title()).isEqualTo("2 avis à donner");
        assertThat(reload(due).getReminderCount()).isEqualTo((short) 1);
        assertThat(reload(dueInFourHours).getReminderCount()).isEqualTo((short) 1);
        assertThat(reload(dueInFourHours).getUpdatedAt()).isEqualTo(now);
    }

    /** Une demande qui devient due après le push (colis rattrapé) attend le lendemain. */
    @Test
    void alreadyRemindedLessThan20HoursAgo_waits() {
        UserEntity rater = user("Awa");
        request(rater, user("Moussa"), now.minusHours(25));
        scheduler(NOON, true).run();
        RatingRequestEntity late = request(rater, user("Fatou"), now.minusDays(2));

        scheduler(NOON.plus(Duration.ofHours(3)), true).run();

        assertThat(reload(late).getReminderCount()).isZero();
        verify(dispatcher, times(1)).notifyUser(eq(rater.getId()), anyString(), anyString(), anyMap());

        scheduler(NOON.plus(Duration.ofHours(23)), true).run();

        assertThat(reload(late).getReminderCount()).isEqualTo((short) 1);
        verify(dispatcher, times(2)).notifyUser(eq(rater.getId()), anyString(), anyString(), anyMap());
    }

    /** Rien n'est dû maintenant : une échéance dans les 24 h ne déclenche pas de push à elle seule. */
    @Test
    void dueOnlyWithinTheNext24Hours_nothingYet() {
        UserEntity rater = user("Awa");
        request(rater, user("Moussa"), now.minusHours(20));

        scheduler(NOON, true).run();

        assertNoPush(rater);
    }

    /** La file des avis ne montre pas ces demandes : un rappel mènerait à un écran vide. */
    @Test
    void ratedUserBlockedOrDeleted_skipped() {
        UserEntity rater = user("Awa");
        UserEntity blocked = user("Moussa");
        UserEntity deleted = user("Fatou");
        RatingRequestEntity toBlocked = request(rater, blocked, now.minusDays(2));
        RatingRequestEntity toDeleted = request(rater, deleted, now.minusDays(2));
        BlockVisibility hiding = mock(BlockVisibility.class);
        when(hiding.hiddenUserIdsFor(rater.getId())).thenReturn(Set.of(blocked.getId()));
        deleted.setDeletedAt(now);
        userRepository.saveAndFlush(deleted);

        scheduler(NOON, true, hiding, RatingReminderScheduler.BATCH_SIZE).run();

        assertNoPush(rater);
        assertThat(reload(toBlocked).getReminderCount()).isZero();
        assertThat(reload(toDeleted).getReminderCount()).isZero();
    }

    @Test
    void suspendedRater_skipped() {
        UserEntity rater = user("Awa");
        rater.setStatus(UserStatus.SUSPENDED);
        userRepository.saveAndFlush(rater);
        request(rater, user("Moussa"), now.minusDays(2));

        scheduler(NOON, true).run();

        assertNoPush(rater);
    }

    @Test
    void sendFailure_doesNotStopTheOthers_andIsNotReplayed() {
        UserEntity failing = user("Awa");
        UserEntity other = user("Binta");
        RatingRequestEntity r = request(failing, user("Moussa"), now.minusDays(2));
        request(other, user("Fatou"), now.minusDays(2));
        doThrow(new IllegalStateException("FCM")).when(dispatcher)
                .notifyUser(eq(failing.getId()), anyString(), anyString(), anyMap());

        // Pages d'un seul noteur : le parcours va quand même au bout.
        scheduler(NOON, true, blockVisibility, 1).run();

        verify(dispatcher).notifyUser(eq(other.getId()), anyString(), anyString(), anyMap());
        assertThat(reload(r).getReminderCount()).isEqualTo((short) 1);
    }

    /** Avis donné entre la sélection et la réservation : la mise à jour conditionnelle ne touche rien. */
    @Test
    void reserveReminder_ignoresARequestAnsweredMeanwhile() {
        RatingRequestEntity r = request(user("Awa"), user("Moussa"), now.minusDays(2));
        r.setStatus(RatingRequestStatus.DONE);
        requestRepository.saveAndFlush(r);

        Integer updated = new TransactionTemplate(transactionManager).execute(
                s -> requestRepository.reserveReminder(r.getId(), (short) 0, (short) 1, now, now.minusDays(1)));

        assertThat(updated).isZero();
        assertThat(reload(r).getStatus()).isEqualTo(RatingRequestStatus.DONE);
    }

    // --- Outils ---

    private record Push(String title, String body, Map<String, String> data) {}

    @SuppressWarnings("unchecked")
    private Push onlyPush(UserEntity rater) {
        ArgumentCaptor<String> title = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Map<String, String>> data = ArgumentCaptor.forClass(Map.class);
        verify(dispatcher).notifyUser(eq(rater.getId()), title.capture(), body.capture(), data.capture());
        return new Push(title.getValue(), body.getValue(), data.getValue());
    }

    private void assertNoPush(UserEntity rater) {
        verify(dispatcher, never()).notifyUser(eq(rater.getId()), anyString(), anyString(), anyMap());
    }

    private RatingReminderScheduler scheduler(Instant instant, boolean enabled) {
        return scheduler(instant, enabled, blockVisibility, RatingReminderScheduler.BATCH_SIZE);
    }

    private RatingReminderScheduler scheduler(Instant instant, boolean enabled, BlockVisibility visibility,
                                              int batchSize) {
        var properties = new RatingReminderProperties(enabled,
                List.of(Duration.ofDays(1), Duration.ofDays(3)), 10, 20);
        return new RatingReminderScheduler(requestRepository, userRepository, announcementRepository, bidRepository,
                visibility, dispatcher, auditService, transactionManager, properties,
                Clock.fixed(instant, ZoneOffset.UTC), batchSize);
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private UserEntity user(String firstName) {
        UserEntity user = new UserEntity();
        user.setFirebaseUid("rating-reminder-" + UUID.randomUUID());
        user.setFirstName(firstName);
        user.setStatus(UserStatus.ACTIVE);
        user.setKycStatus(KycStatus.VERIFIED);
        user.setRoles(Set.of(Role.SENDER));
        user.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
        return userRepository.saveAndFlush(user);
    }

    /** Demande en attente (colis livré), échéance à 14 jours de la livraison. */
    private RatingRequestEntity request(UserEntity rater, UserEntity rated, LocalDateTime deliveredAt) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(rated.getId());
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureDate(LocalDate.of(2026, 11, 20));
        a.setTransportMode(TransportMode.PLANE);
        a.setPickupAddressLabel("Paris CDG");
        a.setPickupLat(new BigDecimal("48.860000"));
        a.setPickupLng(new BigDecimal("2.350000"));
        a.setDeliveryAddressLabel("Dakar Plateau");
        a.setDeliveryLat(new BigDecimal("14.690000"));
        a.setDeliveryLng(new BigDecimal("-17.440000"));
        a.setAvailableKg(new BigDecimal("10.00"));
        a.setTotalKg(new BigDecimal("10.00"));
        a.setPricePerKg(new BigDecimal("8.00"));
        a.setTimezone("Europe/Paris");
        a.setStatus(AnnouncementStatus.ACTIVE);
        a = announcementRepository.saveAndFlush(a);

        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(a.getId());
        bid.setSenderId(rater.getId());
        bid.setWeightKg(new BigDecimal("3.00"));
        bid.setStatus(BidStatus.COMPLETED);
        bid.setQrToken(UUID.randomUUID().toString());
        bid.setTrackingToken(UUID.randomUUID().toString());
        bid.setTrackingNumber("DNY" + String.format("%09d", Math.floorMod(System.nanoTime(), 1_000_000_000L)));
        bid.markDelivered(deliveredAt);
        bid = bidRepository.saveAndFlush(bid);

        RatingRequestEntity r = new RatingRequestEntity();
        r.setRaterId(rater.getId());
        r.setRatedUserId(rated.getId());
        r.setAnnouncementId(a.getId());
        r.setRaterRole(RatingRaterRole.SENDER);
        r.setFirstDeliveredAt(deliveredAt);
        r.setLastDeliveredAt(deliveredAt);
        r.setExpiresAt(deliveredAt.plusDays(14));
        r.setBidIds(new HashSet<>(Set.of(bid.getId())));
        return requestRepository.saveAndFlush(r);
    }

    private RatingRequestEntity reload(RatingRequestEntity r) {
        return requestRepository.findById(r.getId()).orElseThrow();
    }

    private long audits(UserEntity rater) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_log WHERE entity_type = 'USER' AND entity_id = ? "
                        + "AND action = 'RATING_REMINDER_SENT'", Long.class, rater.getId());
        return count == null ? 0 : count;
    }
}
