package com.yadony.api.ratings;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.AuditService;
import com.yadony.api.disputes.DisputeEntity;
import com.yadony.api.disputes.DisputeRepository;
import com.yadony.api.disputes.DisputeTypes;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.TransportMode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/**
 * Ordonnanceur du cycle de vie des demandes d'avis, sur la base réelle (H2) et une horloge fixe : rattrapage des
 * demandes perdues, suspension et levée selon les litiges, échéance à J+14 et filet de publication.
 */
@SpringBootTest
@ActiveProfiles("test")
class RatingLifecycleSchedulerTest {

    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired RatingRequestRepository requestRepository;
    @Autowired RatingRepository ratingRepository;
    @Autowired DisputeRepository disputeRepository;
    @Autowired RatingRequestService requestService;
    @Autowired RatingPublicationService publicationService;
    @Autowired AuditService auditService;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;

    private LocalDateTime now;
    private RatingLifecycleScheduler scheduler;

    @BeforeEach
    void setUp() {
        Instant instant = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        now = LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
        scheduler = schedulerWith(requestService);
    }

    private RatingLifecycleScheduler schedulerWith(RatingRequestService service) {
        return schedulerWith(service, publicationService, RatingLifecycleScheduler.BATCH_SIZE);
    }

    private RatingLifecycleScheduler schedulerWith(RatingRequestService service, RatingPublicationService publication,
                                                   int batchSize) {
        return new RatingLifecycleScheduler(requestRepository, ratingRepository, disputeRepository, service,
                publication, auditService, transactionManager,
                Clock.fixed(now.toInstant(ZoneOffset.UTC), ZoneOffset.UTC), batchSize);
    }

    // --- Échéance (brief) ---

    @Test
    void expiresPendingAfter14Days() {
        Trip trip = trip(now.minusDays(15));
        RatingRequestEntity pending = persistRequest(trip, trip.sender, trip.traveler, RatingRequestStatus.PENDING,
                now.minusDays(1), null);

        scheduler.run();

        assertThat(reload(pending).getStatus()).isEqualTo(RatingRequestStatus.EXPIRED);
        assertThat(audits(pending, "RATING_REQUEST_EXPIRED")).isEqualTo(1);
    }

    @Test
    void publishesHiddenRatingAfter14Days_evenIfMirrorPending() {
        Trip trip = trip(now.minusDays(15));
        RatingEntity rating = persistRating(trip, trip.sender, trip.traveler);
        RatingRequestEntity done = persistRequest(trip, trip.sender, trip.traveler, RatingRequestStatus.DONE,
                now.minusDays(1), rating.getId());
        // Miroir encore en attente, échéance plus tardive : la publication forcée ne l'attend pas.
        RatingRequestEntity mirror = persistRequest(trip, trip.traveler, trip.sender, RatingRequestStatus.PENDING,
                now.plusDays(3), null);

        scheduler.run();

        assertThat(ratingRepository.findById(rating.getId()).orElseThrow().getPublishedAt()).isNotNull();
        assertThat(reload(done).getStatus()).isEqualTo(RatingRequestStatus.DONE);
        assertThat(reload(mirror).getStatus()).isEqualTo(RatingRequestStatus.PENDING);
    }

    @Test
    void skipsOnHold() {
        Trip trip = trip(now.minusDays(15));
        openDispute(trip);
        RatingEntity rating = persistRating(trip, trip.sender, trip.traveler);
        RatingRequestEntity done = persistRequest(trip, trip.sender, trip.traveler, RatingRequestStatus.DONE,
                now.minusDays(1), rating.getId(), true);
        RatingRequestEntity pending = persistRequest(trip, trip.traveler, trip.sender, RatingRequestStatus.PENDING,
                now.minusDays(1), null, true);

        scheduler.run();

        assertThat(reload(pending).getStatus()).isEqualTo(RatingRequestStatus.PENDING);
        assertThat(reload(pending).isOnHold()).isTrue();
        assertThat(audits(pending, "RATING_REQUEST_EXPIRED")).isZero();
        assertThat(ratingRepository.findById(rating.getId()).orElseThrow().getPublishedAt()).isNull();
        assertThat(reload(done).isOnHold()).isTrue();
    }

    @Test
    void secondRun_noop() {
        Trip trip = trip(now.minusDays(15));
        RatingEntity rating = persistRating(trip, trip.sender, trip.traveler);
        RatingRequestEntity done = persistRequest(trip, trip.sender, trip.traveler, RatingRequestStatus.DONE,
                now.minusDays(1), rating.getId());
        RatingRequestEntity pending = persistRequest(trip, trip.traveler, trip.sender, RatingRequestStatus.PENDING,
                now.minusDays(1), null);

        scheduler.run();
        LocalDateTime publishedAt = ratingRepository.findById(rating.getId()).orElseThrow().getPublishedAt();
        LocalDateTime pendingUpdatedAt = reload(pending).getUpdatedAt();

        scheduler.run();

        assertThat(reload(pending).getStatus()).isEqualTo(RatingRequestStatus.EXPIRED);
        assertThat(reload(pending).getUpdatedAt()).isEqualTo(pendingUpdatedAt);
        assertThat(audits(pending, "RATING_REQUEST_EXPIRED")).isEqualTo(1);
        assertThat(ratingRepository.findById(rating.getId()).orElseThrow().getPublishedAt()).isEqualTo(publishedAt);
        assertThat(audits("RATING", rating.getId(), "RATING_PUBLISHED")).isEqualTo(1);
        assertThat(reload(done).getStatus()).isEqualTo(RatingRequestStatus.DONE);
    }

    // --- Rattrapage des demandes perdues ---

    @Test
    void catchUp_createsMissingRequestsForRecentDeliveries() {
        Trip trip = trip(now.minusDays(2));

        scheduler.run();

        List<RatingRequestEntity> requests = requestRepository.findAllByBidId(trip.bid.getId());
        assertThat(requests).hasSize(2);
        assertThat(requests).allSatisfy(r -> {
            assertThat(r.getStatus()).isEqualTo(RatingRequestStatus.PENDING);
            assertThat(r.getExpiresAt()).isEqualTo(trip.bid.getDeliveredAt().plusDays(14));
        });

        scheduler.run(); // idempotent : rien de plus
        assertThat(requestRepository.findAllByBidId(trip.bid.getId())).hasSize(2);
    }

    @Test
    void catchUp_ignoresOldDeliveriesAndBidsNotCompleted() {
        Trip old = trip(now.minusDays(15));
        Trip notCompleted = trip(now.minusDays(2));
        notCompleted.bid.setStatus(BidStatus.IN_TRANSIT);
        bidRepository.saveAndFlush(notCompleted.bid);

        scheduler.run();

        assertThat(requestRepository.findAllByBidId(old.bid.getId())).isEmpty();
        assertThat(requestRepository.findAllByBidId(notCompleted.bid.getId())).isEmpty();
    }

    @Test
    void catchUp_oneFailureDoesNotStopTheOthers() {
        Trip failing = trip(now.minusDays(3));
        Trip ok = trip(now.minusDays(2));
        RatingRequestService service = mock(RatingRequestService.class);
        doThrow(new IllegalStateException("panne")).when(service).recordDelivery(eq(failing.bid.getId()), any());
        RatingRequestService real = requestService;
        org.mockito.Mockito.doAnswer(inv -> real.recordDelivery(inv.getArgument(0), inv.getArgument(1)))
                .when(service).recordDelivery(eq(ok.bid.getId()), any());

        // Lots d'un seul colis : le colis en échec ne bloque pas l'autre, quel que soit l'ordre des identifiants.
        schedulerWith(service, publicationService, 1).run();
        schedulerWith(service, publicationService, 1).run();

        assertThat(requestRepository.findAllByBidId(failing.bid.getId())).isEmpty();
        assertThat(requestRepository.findAllByBidId(ok.bid.getId())).hasSize(2);
    }

    // --- Réconciliation des suspensions ---

    @Test
    void holdReconciliation_releasesRequestWithoutOpenDisputeAndPublishes() {
        Trip trip = trip(now.minusDays(3));
        RatingEntity bySender = persistRating(trip, trip.sender, trip.traveler);
        RatingEntity byTraveler = persistRating(trip, trip.traveler, trip.sender);
        RatingRequestEntity a = persistRequest(trip, trip.sender, trip.traveler, RatingRequestStatus.DONE,
                now.plusDays(11), bySender.getId(), true);
        RatingRequestEntity b = persistRequest(trip, trip.traveler, trip.sender, RatingRequestStatus.DONE,
                now.plusDays(11), byTraveler.getId(), true);
        DisputeEntity resolved = openDispute(trip);
        resolved.setStatus(DisputeTypes.STATUS_RESOLVED);
        disputeRepository.saveAndFlush(resolved);

        scheduler.run();

        assertThat(reload(a).isOnHold()).isFalse();
        assertThat(reload(b).isOnHold()).isFalse();
        assertThat(ratingRepository.findById(bySender.getId()).orElseThrow().getPublishedAt()).isNotNull();
        assertThat(ratingRepository.findById(byTraveler.getId()).orElseThrow().getPublishedAt()).isNotNull();
    }

    @Test
    void holdReconciliation_holdsRequestWhoseBidHasAnOpenDispute() {
        Trip trip = trip(now.minusDays(3));
        openDispute(trip);
        RatingEntity rating = persistRating(trip, trip.sender, trip.traveler);
        RatingRequestEntity done = persistRequest(trip, trip.sender, trip.traveler, RatingRequestStatus.DONE,
                now.plusDays(11), rating.getId());
        RatingRequestEntity pending = persistRequest(trip, trip.traveler, trip.sender, RatingRequestStatus.PENDING,
                now.plusDays(11), null);

        scheduler.run();

        assertThat(reload(done).isOnHold()).isTrue();
        assertThat(reload(pending).isOnHold()).isTrue();
        assertThat(ratingRepository.findById(rating.getId()).orElseThrow().getPublishedAt()).isNull();
    }

    // --- Filet de publication ---

    @Test
    void retry_publishesDoneRequestsWhoseMirrorIsDone() {
        Trip trip = trip(now.minusDays(3));
        RatingEntity bySender = persistRating(trip, trip.sender, trip.traveler);
        RatingEntity byTraveler = persistRating(trip, trip.traveler, trip.sender);
        persistRequest(trip, trip.sender, trip.traveler, RatingRequestStatus.DONE, now.plusDays(11), bySender.getId());
        persistRequest(trip, trip.traveler, trip.sender, RatingRequestStatus.DONE, now.plusDays(11), byTraveler.getId());

        scheduler.run();

        assertThat(ratingRepository.findById(bySender.getId()).orElseThrow().getPublishedAt()).isNotNull();
        assertThat(ratingRepository.findById(byTraveler.getId()).orElseThrow().getPublishedAt()).isNotNull();
    }

    @Test
    void retry_keepsRatingHiddenWhileMirrorIsPending() {
        Trip trip = trip(now.minusDays(3));
        RatingEntity bySender = persistRating(trip, trip.sender, trip.traveler);
        persistRequest(trip, trip.sender, trip.traveler, RatingRequestStatus.DONE, now.plusDays(11), bySender.getId());
        persistRequest(trip, trip.traveler, trip.sender, RatingRequestStatus.PENDING, now.plusDays(11), null);

        scheduler.run();

        assertThat(ratingRepository.findById(bySender.getId()).orElseThrow().getPublishedAt()).isNull();
    }

    // --- Correctif relecture : sélection alignée sur recordDelivery, lots jamais bloqués ---

    private static final UUID FIRST = new UUID(0L, 0L);

    private List<UUID> lostBidIds() {
        return requestRepository.findLostDeliveries(now.minusDays(14), FIRST,
                        org.springframework.data.domain.PageRequest.of(0, 100_000)).stream()
                .map(RatingRequestRepository.LostDelivery::getBidId).toList();
    }

    @Test
    void catchUp_ignoresBidWhoseSenderIsTheTraveler() {
        Trip trip = trip(now.minusDays(2));
        trip.bid.setSenderId(trip.traveler.getId());
        bidRepository.saveAndFlush(trip.bid);

        assertThat(lostBidIds()).doesNotContain(trip.bid.getId());
        scheduler.run();
        assertThat(requestRepository.findAllByBidId(trip.bid.getId())).isEmpty();
    }

    @Test
    void catchUp_ignoresBidOfDeletedAnnouncement() {
        Trip trip = trip(now.minusDays(2));
        AnnouncementEntity announcement = announcementRepository.findById(trip.announcement.getId()).orElseThrow();
        announcement.setDeletedAt(now);
        announcementRepository.saveAndFlush(announcement);

        assertThat(lostBidIds()).doesNotContain(trip.bid.getId());
        scheduler.run();
        assertThat(requestRepository.findAllByBidId(trip.bid.getId())).isEmpty();
    }

    @Test
    void catchUp_selectsRecentCompletedBidWithoutRequest() {
        Trip trip = trip(now.minusDays(2));

        assertThat(lostBidIds()).contains(trip.bid.getId());
    }

    @Test
    void expiry_alwaysFailingRequestDoesNotBlockTheOthers() {
        Trip failingTrip = trip(now.minusDays(15));
        RatingEntity rating = persistRating(failingTrip, failingTrip.sender, failingTrip.traveler);
        RatingRequestEntity failing = persistRequest(failingTrip, failingTrip.sender, failingTrip.traveler,
                RatingRequestStatus.DONE, now.minusDays(1), rating.getId());
        Trip okTrip = trip(now.minusDays(15));
        RatingRequestEntity pending = persistRequest(okTrip, okTrip.sender, okTrip.traveler,
                RatingRequestStatus.PENDING, now.minusDays(1), null);
        RatingPublicationService publication = mock(RatingPublicationService.class);
        doThrow(new IllegalStateException("panne")).when(publication).forcePublish(any());

        // Lots d'un seul élément : la demande en échec reste candidate, la suivante est quand même traitée.
        schedulerWith(requestService, publication, 1).run();

        assertThat(reload(pending).getStatus()).isEqualTo(RatingRequestStatus.EXPIRED);
        assertThat(reload(failing).getStatus()).isEqualTo(RatingRequestStatus.DONE);
        assertThat(ratingRepository.findById(rating.getId()).orElseThrow().getPublishedAt()).isNull();
    }

    @Test
    void shouldHold_reusesTheQueryPredicate() {
        Trip trip = trip(now.minusDays(3));
        openDispute(trip);
        RatingEntity published = persistRating(trip, trip.sender, trip.traveler);
        published.setPublishedAt(now);
        ratingRepository.saveAndFlush(published);
        RatingEntity hidden = persistRating(trip, trip.traveler, trip.sender);

        RatingRequestEntity donePublished = request(trip, RatingRequestStatus.DONE, published.getId(), false);
        RatingRequestEntity doneHidden = request(trip, RatingRequestStatus.DONE, hidden.getId(), false);
        RatingRequestEntity pending = request(trip, RatingRequestStatus.PENDING, null, false);
        RatingRequestEntity expired = request(trip, RatingRequestStatus.EXPIRED, null, false);
        RatingRequestEntity alreadyHeld = request(trip, RatingRequestStatus.PENDING, null, true);

        assertThat(scheduler.shouldHold(donePublished)).isFalse();
        assertThat(scheduler.shouldHold(doneHidden)).isTrue();
        assertThat(scheduler.shouldHold(pending)).isTrue();
        assertThat(scheduler.shouldHold(expired)).isFalse();
        assertThat(scheduler.shouldHold(alreadyHeld)).isFalse();

        Trip calm = trip(now.minusDays(3)); // aucun litige
        assertThat(scheduler.shouldHold(request(calm, RatingRequestStatus.PENDING, null, false))).isFalse();
    }

    /** Demande en mémoire (non persistée) pour tester la revérification seule. */
    private static RatingRequestEntity request(Trip trip, RatingRequestStatus status, UUID ratingId, boolean onHold) {
        RatingRequestEntity r = new RatingRequestEntity();
        r.setStatus(status);
        r.setRatingId(ratingId);
        r.setOnHold(onHold);
        r.setBidIds(new HashSet<>(Set.of(trip.bid.getId())));
        return r;
    }

    // --- Outils ---

    private record Trip(UserEntity sender, UserEntity traveler, AnnouncementEntity announcement, BidEntity bid) {}

    private Trip trip(LocalDateTime deliveredAt) {
        UserEntity traveler = persistUser(Role.TRAVELER);
        UserEntity sender = persistUser(Role.SENDER);
        AnnouncementEntity announcement = persistAnnouncement(traveler.getId());
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(announcement.getId());
        bid.setSenderId(sender.getId());
        bid.setWeightKg(new BigDecimal("3.00"));
        bid.setStatus(BidStatus.COMPLETED);
        bid.setQrToken(UUID.randomUUID().toString());
        bid.setTrackingToken(UUID.randomUUID().toString());
        bid.setTrackingNumber("DNY" + String.format("%09d", Math.floorMod(System.nanoTime(), 1_000_000_000L)));
        bid.markDelivered(deliveredAt);
        return new Trip(sender, traveler, announcement, bidRepository.saveAndFlush(bid));
    }

    private UserEntity persistUser(Role role) {
        UserEntity user = new UserEntity();
        user.setFirebaseUid("rating-lifecycle-" + UUID.randomUUID());
        user.setFirstName("Test");
        user.setStatus(UserStatus.ACTIVE);
        user.setKycStatus(KycStatus.VERIFIED);
        user.setRoles(Set.of(role));
        user.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
        return userRepository.saveAndFlush(user);
    }

    private AnnouncementEntity persistAnnouncement(UUID travelerId) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(travelerId);
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureDate(LocalDate.now().minusDays(20));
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
        return announcementRepository.saveAndFlush(a);
    }

    private RatingEntity persistRating(Trip trip, UserEntity rater, UserEntity rated) {
        RatingEntity r = new RatingEntity();
        r.setRaterId(rater.getId());
        r.setRatedUserId(rated.getId());
        r.setBidId(trip.bid.getId());
        r.setStars(5);
        return ratingRepository.saveAndFlush(r);
    }

    private RatingRequestEntity persistRequest(Trip trip, UserEntity rater, UserEntity rated,
                                               RatingRequestStatus status, LocalDateTime expiresAt, UUID ratingId) {
        return persistRequest(trip, rater, rated, status, expiresAt, ratingId, false);
    }

    private RatingRequestEntity persistRequest(Trip trip, UserEntity rater, UserEntity rated,
                                               RatingRequestStatus status, LocalDateTime expiresAt, UUID ratingId,
                                               boolean onHold) {
        RatingRequestEntity r = new RatingRequestEntity();
        r.setRaterId(rater.getId());
        r.setRatedUserId(rated.getId());
        r.setAnnouncementId(trip.announcement.getId());
        r.setRaterRole(rater.equals(trip.sender) ? RatingRaterRole.SENDER : RatingRaterRole.TRAVELER);
        r.setStatus(status);
        r.setFirstDeliveredAt(expiresAt.minusDays(14));
        r.setLastDeliveredAt(expiresAt.minusDays(14));
        r.setExpiresAt(expiresAt);
        r.setOnHold(onHold);
        r.setRatingId(ratingId);
        r.setBidIds(new HashSet<>(Set.of(trip.bid.getId())));
        RatingRequestEntity saved = requestRepository.saveAndFlush(r);
        if (ratingId != null) {
            RatingEntity rating = ratingRepository.findById(ratingId).orElseThrow();
            rating.setRatingRequestId(saved.getId());
            ratingRepository.saveAndFlush(rating);
        }
        return saved;
    }

    private DisputeEntity openDispute(Trip trip) {
        DisputeEntity d = new DisputeEntity();
        d.setBidId(trip.bid.getId());
        d.setSenderId(trip.sender.getId());
        d.setTravelerId(trip.traveler.getId());
        d.setType("SENDER_NO_SHOW_CONTESTED");
        return disputeRepository.saveAndFlush(d);
    }

    private RatingRequestEntity reload(RatingRequestEntity r) {
        return requestRepository.findById(r.getId()).orElseThrow();
    }

    private long audits(RatingRequestEntity r, String action) {
        return audits("RATING_REQUEST", r.getId(), action);
    }

    /** Compte en SQL : le payload JSONB n'est pas relu (H2 le renvoie en chaîne). */
    private long audits(String entityType, UUID entityId, String action) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM audit_log WHERE entity_type = ? AND entity_id = ? AND action = ?",
                Long.class, entityType, entityId, action);
        return count == null ? 0 : count;
    }
}
