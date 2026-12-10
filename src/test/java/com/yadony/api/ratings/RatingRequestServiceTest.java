package com.yadony.api.ratings;

import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Naissance et extension des demandes d'avis à chaque livraison (repository simulé en mémoire). */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RatingRequestServiceTest {

    @Mock BidRepository bidRepository;
    @Mock AnnouncementRepository announcementRepository;
    @Mock RatingRequestRepository requestRepository;
    @Mock com.yadony.api.disputes.DisputeRepository disputeRepository;
    @Mock RatingRepository ratingRepository;

    private final List<RatingRequestEntity> store = new ArrayList<>();
    private final UUID travelerId = UUID.randomUUID();
    private final UUID senderId = UUID.randomUUID();
    private final UUID announcementId = UUID.randomUUID();
    private RatingRequestService service;

    @BeforeEach
    void setUp() {
        service = new RatingRequestService(bidRepository, announcementRepository, requestRepository,
                disputeRepository, ratingRepository);
        when(requestRepository.findByRaterIdAndRatedUserIdAndAnnouncementId(any(), any(), any()))
                .thenAnswer(inv -> store.stream()
                        .filter(r -> r.getRaterId().equals(inv.getArgument(0))
                                && r.getRatedUserId().equals(inv.getArgument(1))
                                && r.getAnnouncementId().equals(inv.getArgument(2)))
                        .findFirst());
        when(requestRepository.saveAndFlush(any(RatingRequestEntity.class))).thenAnswer(inv -> {
            RatingRequestEntity r = inv.getArgument(0);
            if (!store.contains(r)) store.add(r);
            return r;
        });
        AnnouncementEntity announcement = new AnnouncementEntity();
        announcement.setTravelerId(travelerId);
        when(announcementRepository.findById(announcementId)).thenReturn(Optional.of(announcement));
    }

    private UUID bid(UUID sender, UUID announcement) {
        UUID id = UUID.randomUUID();
        BidEntity bid = new BidEntity();
        bid.setSenderId(sender);
        bid.setAnnouncementId(announcement);
        when(bidRepository.findById(id)).thenReturn(Optional.of(bid));
        return id;
    }

    private RatingRequestEntity find(UUID rater, UUID rated) {
        return store.stream().filter(r -> r.getRaterId().equals(rater) && r.getRatedUserId().equals(rated))
                .findFirst().orElseThrow();
    }

    @Test
    @DisplayName("première livraison : deux demandes en attente, échéance à 14 jours")
    void firstDelivery_createsTwoPendingRequests() {
        UUID bidId = bid(senderId, announcementId);
        LocalDateTime delivered = LocalDateTime.of(2026, 12, 1, 10, 0);

        List<RatingRequestEntity> result = service.recordDelivery(bidId, delivered);

        assertThat(result).hasSize(2);
        RatingRequestEntity bySender = find(senderId, travelerId);
        RatingRequestEntity byTraveler = find(travelerId, senderId);
        assertThat(bySender.getRaterRole()).isEqualTo(RatingRaterRole.SENDER);
        assertThat(byTraveler.getRaterRole()).isEqualTo(RatingRaterRole.TRAVELER);
        for (RatingRequestEntity r : List.of(bySender, byTraveler)) {
            assertThat(r.getStatus()).isEqualTo(RatingRequestStatus.PENDING);
            assertThat(r.getAnnouncementId()).isEqualTo(announcementId);
            assertThat(r.getBidIds()).containsExactly(bidId);
            assertThat(r.getFirstDeliveredAt()).isEqualTo(delivered);
            assertThat(r.getLastDeliveredAt()).isEqualTo(delivered);
            assertThat(r.getExpiresAt()).isEqualTo(delivered.plusDays(14));
        }
    }

    @Test
    @DisplayName("2e colis de la même paire sur le même trajet : une demande par sens, échéance repoussée")
    void secondBidSamePairSameTrip_extendsExisting() {
        UUID first = bid(senderId, announcementId);
        UUID second = bid(senderId, announcementId);
        LocalDateTime d1 = LocalDateTime.of(2026, 12, 1, 10, 0);
        LocalDateTime d2 = LocalDateTime.of(2026, 12, 5, 18, 30);

        service.recordDelivery(first, d1);
        service.recordDelivery(second, d2);

        assertThat(store).hasSize(2);
        for (RatingRequestEntity r : store) {
            assertThat(r.getBidIds()).containsExactlyInAnyOrder(first, second);
            assertThat(r.getFirstDeliveredAt()).isEqualTo(d1);
            assertThat(r.getLastDeliveredAt()).isEqualTo(d2);
            assertThat(r.getExpiresAt()).isEqualTo(d2.plusDays(14));
            assertThat(r.getStatus()).isEqualTo(RatingRequestStatus.PENDING);
        }
    }

    @Test
    @DisplayName("2e colis après un avis donné : la demande reste DONE, le colis est ajouté")
    void secondBidAfterRated_staysDone() {
        UUID first = bid(senderId, announcementId);
        UUID second = bid(senderId, announcementId);
        service.recordDelivery(first, LocalDateTime.of(2026, 12, 1, 10, 0));
        RatingRequestEntity bySender = find(senderId, travelerId);
        bySender.setStatus(RatingRequestStatus.DONE);
        bySender.setRatingId(UUID.randomUUID());

        service.recordDelivery(second, LocalDateTime.of(2026, 12, 5, 10, 0));

        assertThat(bySender.getStatus()).isEqualTo(RatingRequestStatus.DONE);
        assertThat(bySender.getBidIds()).containsExactlyInAnyOrder(first, second);
        assertThat(find(travelerId, senderId).getStatus()).isEqualTo(RatingRequestStatus.PENDING);
    }

    @Test
    @DisplayName("2e colis après l'échéance : la demande est rouverte avec une nouvelle échéance")
    void secondBidAfterExpired_reopens() {
        UUID first = bid(senderId, announcementId);
        UUID second = bid(senderId, announcementId);
        service.recordDelivery(first, LocalDateTime.of(2026, 12, 1, 10, 0));
        RatingRequestEntity bySender = find(senderId, travelerId);
        bySender.setStatus(RatingRequestStatus.EXPIRED);
        bySender.setReminderCount((short) 2);
        bySender.setLastReminderAt(LocalDateTime.of(2026, 12, 10, 9, 0));
        bySender.setOnHold(true);
        LocalDateTime d2 = LocalDateTime.of(2026, 12, 20, 10, 0);

        service.recordDelivery(second, d2);

        assertThat(bySender.getStatus()).isEqualTo(RatingRequestStatus.PENDING);
        assertThat(bySender.getExpiresAt()).isEqualTo(d2.plusDays(14));
        assertThat(bySender.getReminderCount()).isZero();
        assertThat(bySender.getLastReminderAt()).isNull();
        assertThat(bySender.isOnHold()).isTrue();
    }

    @Test
    @DisplayName("2e colis sur une demande en attente : prolongée, compteurs de rappel conservés")
    void secondBidWhilePending_keepsReminderCounters() {
        UUID first = bid(senderId, announcementId);
        UUID second = bid(senderId, announcementId);
        service.recordDelivery(first, LocalDateTime.of(2026, 12, 1, 10, 0));
        RatingRequestEntity bySender = find(senderId, travelerId);
        LocalDateTime reminded = LocalDateTime.of(2026, 12, 4, 9, 0);
        bySender.setReminderCount((short) 2);
        bySender.setLastReminderAt(reminded);

        service.recordDelivery(second, LocalDateTime.of(2026, 12, 5, 10, 0));

        assertThat(bySender.getStatus()).isEqualTo(RatingRequestStatus.PENDING);
        assertThat(bySender.getReminderCount()).isEqualTo((short) 2);
        assertThat(bySender.getLastReminderAt()).isEqualTo(reminded);
    }

    @Test
    @DisplayName("même colis rejoué : rien ne change")
    void sameBidTwice_isIdempotent() {
        UUID bidId = bid(senderId, announcementId);
        LocalDateTime d1 = LocalDateTime.of(2026, 12, 1, 10, 0);
        service.recordDelivery(bidId, d1);

        service.recordDelivery(bidId, d1.plusDays(3));

        assertThat(store).hasSize(2);
        for (RatingRequestEntity r : store) {
            assertThat(r.getBidIds()).containsExactly(bidId);
            assertThat(r.getLastDeliveredAt()).isEqualTo(d1);
            assertThat(r.getExpiresAt()).isEqualTo(d1.plusDays(14));
        }
    }

    @Test
    @DisplayName("autre expéditeur sur le même trajet : demandes distinctes")
    void otherSenderSameTrip_createsSeparateRequests() {
        UUID otherSender = UUID.randomUUID();
        UUID first = bid(senderId, announcementId);
        UUID second = bid(otherSender, announcementId);

        service.recordDelivery(first, LocalDateTime.of(2026, 12, 1, 10, 0));
        service.recordDelivery(second, LocalDateTime.of(2026, 12, 2, 10, 0));

        assertThat(store).hasSize(4);
        assertThat(find(senderId, travelerId).getBidIds()).containsExactly(first);
        assertThat(find(otherSender, travelerId).getBidIds()).containsExactly(second);
        assertThat(find(travelerId, otherSender).getBidIds()).containsExactly(second);
    }

    @Test
    @DisplayName("la demande de la paire est verrouillée avant d'être lue")
    void locksRequestRowBeforeReading() {
        UUID bidId = bid(senderId, announcementId);

        service.recordDelivery(bidId, LocalDateTime.of(2026, 12, 1, 10, 0));

        var order = org.mockito.Mockito.inOrder(requestRepository);
        order.verify(requestRepository).lockByTriple(senderId, travelerId, announcementId);
        order.verify(requestRepository).findByRaterIdAndRatedUserIdAndAnnouncementId(senderId, travelerId, announcementId);
        order.verify(requestRepository).lockByTriple(travelerId, senderId, announcementId);
    }

    @Test
    @DisplayName("colis ou trajet introuvable : aucune demande")
    void unknownBidOrAnnouncement_createsNothing() {
        assertThat(service.recordDelivery(UUID.randomUUID(), LocalDateTime.now())).isEmpty();
        UUID orphan = bid(senderId, UUID.randomUUID());
        assertThat(service.recordDelivery(orphan, LocalDateTime.now())).isEmpty();
        verify(requestRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("expéditeur = voyageur : aucune demande (on ne se note pas soi-même)")
    void senderIsTraveler_createsNothing() {
        UUID bidId = bid(travelerId, announcementId);

        assertThat(service.recordDelivery(bidId, LocalDateTime.now())).isEmpty();
        verify(requestRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("colis livré avec un litige déjà ouvert : les deux demandes naissent en attente")
    void deliveryWithOpenDispute_requestsStartOnHold() {
        UUID bidId = bid(senderId, announcementId);
        when(disputeRepository.existsByBidIdAndStatusNot(bidId, "RESOLVED")).thenReturn(true);

        service.recordDelivery(bidId, LocalDateTime.of(2026, 12, 1, 10, 0));

        assertThat(find(senderId, travelerId).isOnHold()).isTrue();
        assertThat(find(travelerId, senderId).isOnHold()).isTrue();
    }

    @Test
    @DisplayName("colis livré sans litige ouvert : demandes pas en attente")
    void deliveryWithoutDispute_requestsNotOnHold() {
        UUID bidId = bid(senderId, announcementId);

        service.recordDelivery(bidId, LocalDateTime.of(2026, 12, 1, 10, 0));

        assertThat(find(senderId, travelerId).isOnHold()).isFalse();
    }

    @Test
    @DisplayName("2e colis avec litige ouvert : la demande existante passe en attente")
    void secondBidWithOpenDispute_existingRequestGoesOnHold() {
        UUID first = bid(senderId, announcementId);
        UUID second = bid(senderId, announcementId);
        when(disputeRepository.existsByBidIdAndStatusNot(second, "RESOLVED")).thenReturn(true);
        service.recordDelivery(first, LocalDateTime.of(2026, 12, 1, 10, 0));
        assertThat(find(senderId, travelerId).isOnHold()).isFalse();

        service.recordDelivery(second, LocalDateTime.of(2026, 12, 2, 10, 0));

        assertThat(find(senderId, travelerId).isOnHold()).isTrue();
        assertThat(find(travelerId, senderId).isOnHold()).isTrue();
    }

    private RatingEntity existingRating(UUID rater, UUID rated, UUID bidId) {
        RatingEntity rating = new RatingEntity();
        org.springframework.test.util.ReflectionTestUtils.setField(rating, "id", UUID.randomUUID());
        rating.setRaterId(rater);
        rating.setRatedUserId(rated);
        rating.setBidId(bidId);
        when(ratingRepository.findByBidIdIn(any())).thenAnswer(inv -> {
            java.util.Collection<UUID> ids = inv.getArgument(0);
            return ids.contains(bidId) ? List.of(rating) : List.of();
        });
        return rating;
    }

    @Test
    @DisplayName("avis déjà donné sur le colis (ancien écran) : la demande naît DONE, liée à l'avis, et l'avis pointe vers elle")
    void alreadyRatedBid_requestBornDoneAndLinked() {
        UUID bidId = bid(senderId, announcementId);
        RatingEntity rating = existingRating(senderId, travelerId, bidId);

        service.recordDelivery(bidId, LocalDateTime.of(2026, 12, 1, 10, 0));

        RatingRequestEntity bySender = find(senderId, travelerId);
        assertThat(bySender.getStatus()).isEqualTo(RatingRequestStatus.DONE);
        assertThat(bySender.getRatingId()).isEqualTo(rating.getId());
        assertThat(rating.getRatingRequestId()).isEqualTo(bySender.getId());
        verify(ratingRepository).save(rating);
        // L'autre sens n'a pas d'avis : il reste à donner.
        assertThat(find(travelerId, senderId).getStatus()).isEqualTo(RatingRequestStatus.PENDING);
    }

    @Test
    @DisplayName("avis déjà rattaché à une demande : il n'est pas réécrit")
    void alreadyRatedBid_ratingAlreadyLinked_notRewritten() {
        UUID bidId = bid(senderId, announcementId);
        RatingEntity rating = existingRating(senderId, travelerId, bidId);
        UUID other = UUID.randomUUID();
        rating.setRatingRequestId(other);

        service.recordDelivery(bidId, LocalDateTime.of(2026, 12, 1, 10, 0));

        assertThat(rating.getRatingRequestId()).isEqualTo(other);
        verify(ratingRepository, never()).save(any());
    }

    @Test
    @DisplayName("2e colis d'une demande en attente dont le noteur a déjà noté ce colis : la demande passe DONE")
    void secondBidAlreadyRated_pendingRequestClosed() {
        UUID first = bid(senderId, announcementId);
        UUID second = bid(senderId, announcementId);
        service.recordDelivery(first, LocalDateTime.of(2026, 12, 1, 10, 0));
        assertThat(find(senderId, travelerId).getStatus()).isEqualTo(RatingRequestStatus.PENDING);
        RatingEntity rating = existingRating(senderId, travelerId, second);

        service.recordDelivery(second, LocalDateTime.of(2026, 12, 2, 10, 0));

        assertThat(find(senderId, travelerId).getStatus()).isEqualTo(RatingRequestStatus.DONE);
        assertThat(find(senderId, travelerId).getRatingId()).isEqualTo(rating.getId());
    }

    @Test
    @DisplayName("avis d'un autre noteur ou sur un autre noté : ignoré")
    void ratingOfSomeoneElse_ignored() {
        UUID bidId = bid(senderId, announcementId);
        existingRating(UUID.randomUUID(), travelerId, bidId);

        service.recordDelivery(bidId, LocalDateTime.of(2026, 12, 1, 10, 0));

        assertThat(find(senderId, travelerId).getStatus()).isEqualTo(RatingRequestStatus.PENDING);
        assertThat(find(travelerId, senderId).getStatus()).isEqualTo(RatingRequestStatus.PENDING);
    }

    @Test
    @DisplayName("recordDelivery(bidId) lit la date de livraison sur le colis, dans la transaction du service")
    void recordDeliveryWithoutDate_usesBidDeliveredAt() {
        UUID bidId = UUID.randomUUID();
        BidEntity bid = new BidEntity();
        bid.setSenderId(senderId);
        bid.setAnnouncementId(announcementId);
        LocalDateTime at = LocalDateTime.of(2026, 12, 1, 9, 0);
        bid.markDelivered(at);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));

        assertThat(service.recordDelivery(bidId)).hasSize(2);

        assertThat(find(senderId, travelerId).getLastDeliveredAt()).isEqualTo(at);
        assertThat(find(senderId, travelerId).getExpiresAt()).isEqualTo(at.plusDays(14));
    }

    @Test
    @DisplayName("recordDelivery(bidId) sans date posée (DeliveredAtListener pas encore passé) : maintenant, en UTC")
    void recordDeliveryWithoutDate_fallsBackToNow() {
        UUID bidId = bid(senderId, announcementId);
        LocalDateTime before = LocalDateTime.now(java.time.ZoneOffset.UTC);

        service.recordDelivery(bidId);

        assertThat(find(senderId, travelerId).getLastDeliveredAt())
                .isBetween(before, LocalDateTime.now(java.time.ZoneOffset.UTC));
    }

    @Test
    @DisplayName("recordDelivery(bidId) : colis introuvable, rien")
    void recordDeliveryWithoutDate_unknownBid() {
        assertThat(service.recordDelivery(UUID.randomUUID())).isEmpty();
        verify(requestRepository, never()).saveAndFlush(any());
    }
}
