package com.yadony.api.ratings;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.disputes.events.DisputeOpenedEvent;
import com.yadony.api.disputes.events.DisputeResolvedEvent;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.TransportMode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;

/** Litige ouvert puis résolu, événements réels après commit : jamais d'exception vers le flux litige. */
@SpringBootTest
@ActiveProfiles("test")
class RatingDisputeListenerIT {

    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired RatingRequestRepository requestRepository;
    @Autowired com.yadony.api.disputes.DisputeRepository disputeRepository;
    @Autowired ApplicationEventPublisher publisher;
    @Autowired PlatformTransactionManager transactionManager;
    @MockitoSpyBean RatingPublicationService publicationService;

    private UserEntity persistUser(Role role) {
        UserEntity user = new UserEntity();
        user.setFirebaseUid("rating-dispute-it-" + UUID.randomUUID());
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
        a.setDepartureDate(LocalDate.now().minusDays(1));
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

    private BidEntity persistBid(UUID announcementId, UUID senderId) {
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(announcementId);
        bid.setSenderId(senderId);
        bid.setWeightKg(new BigDecimal("3.00"));
        bid.setStatus(BidStatus.COMPLETED);
        bid.setQrToken(UUID.randomUUID().toString());
        bid.setTrackingToken(UUID.randomUUID().toString());
        bid.setTrackingNumber("DNY" + String.format("%09d", Math.floorMod(System.nanoTime(), 1_000_000_000L)));
        return bidRepository.saveAndFlush(bid);
    }

    private RatingRequestEntity persistRequest(UUID rater, UUID rated, UUID announcementId, UUID bidId) {
        RatingRequestEntity r = new RatingRequestEntity();
        r.setRaterId(rater);
        r.setRatedUserId(rated);
        r.setAnnouncementId(announcementId);
        r.setRaterRole(RatingRaterRole.SENDER);
        r.setStatus(RatingRequestStatus.PENDING);
        LocalDateTime now = LocalDateTime.now();
        r.setFirstDeliveredAt(now);
        r.setLastDeliveredAt(now);
        r.setExpiresAt(now.plusDays(14));
        r.setBidIds(new HashSet<>(Set.of(bidId)));
        return requestRepository.saveAndFlush(r);
    }

    @Test
    void openedThenResolved_holdsThenReleases_evenWhenPublicationFails() {
        reset(publicationService);
        UserEntity traveler = persistUser(Role.TRAVELER);
        UserEntity sender = persistUser(Role.SENDER);
        AnnouncementEntity announcement = persistAnnouncement(traveler.getId());
        BidEntity bid = persistBid(announcement.getId(), sender.getId());
        RatingRequestEntity bySender = persistRequest(sender.getId(), traveler.getId(), announcement.getId(), bid.getId());
        RatingRequestEntity byTraveler = persistRequest(traveler.getId(), sender.getId(), announcement.getId(), bid.getId());
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        tx.executeWithoutResult(s -> publisher.publishEvent(
                new DisputeOpenedEvent(bid.getId(), sender.getId(), traveler.getId(), "SENDER_NO_SHOW_CONTESTED")));

        assertThat(requestRepository.findById(bySender.getId()).orElseThrow().isOnHold()).isTrue();
        assertThat(requestRepository.findById(byTraveler.getId()).orElseThrow().isOnHold()).isTrue();

        // L'ouverture a créé le vrai litige (DisputeOpenedEventListener) : on le résout comme le ferait l'admin.
        var dispute = disputeRepository.findByBidId(bid.getId()).orElseThrow();
        dispute.setStatus(com.yadony.api.disputes.DisputeTypes.STATUS_RESOLVED);
        disputeRepository.saveAndFlush(dispute);

        doThrow(new IllegalStateException("publication KO")).when(publicationService).tryPublish(any());

        assertThatCode(() -> tx.executeWithoutResult(s -> publisher.publishEvent(new DisputeResolvedEvent(
                UUID.randomUUID(), bid.getId(), sender.getId(), traveler.getId(), "REFUND",
                "SENDER_NO_SHOW_CONTESTED")))).doesNotThrowAnyException();

        assertThat(requestRepository.findById(bySender.getId()).orElseThrow().isOnHold()).isFalse();
        assertThat(requestRepository.findById(byTraveler.getId()).orElseThrow().isOnHold()).isFalse();
        verify(publicationService, org.mockito.Mockito.times(2)).tryPublish(any(RatingRequestEntity.class));
        reset(publicationService);
    }
}
