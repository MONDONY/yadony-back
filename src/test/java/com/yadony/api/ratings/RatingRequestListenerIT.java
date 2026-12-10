package com.yadony.api.ratings;

import com.yadony.api.auth.KycStatus;
import com.yadony.api.auth.Role;
import com.yadony.api.auth.StripeAccountStatus;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.AnnouncementStatus;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import com.yadony.api.matching.TransportMode;
import com.yadony.api.tracking.AdminBidStatusService;
import com.yadony.api.tracking.AdminForcedBidStatus;
import com.yadony.api.tracking.dto.AdminBidStatusChangeRequest;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Les demandes d'avis naissent de la livraison réelle (événement après commit), y compris forcée par l'admin. */
@SpringBootTest
@ActiveProfiles("test")
class RatingRequestListenerIT {

    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired RatingRequestRepository requestRepository;
    @Autowired RatingRepository ratingRepository;
    @Autowired AdminBidStatusService adminBidStatusService;
    @Autowired ApplicationEventPublisher publisher;
    @Autowired PlatformTransactionManager transactionManager;

    private UserEntity persistUser(Role role) {
        UserEntity user = new UserEntity();
        user.setFirebaseUid("rating-request-it-" + UUID.randomUUID());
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

    private BidEntity persistBid(UUID announcementId, UUID senderId, BidStatus status) {
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(announcementId);
        bid.setSenderId(senderId);
        bid.setWeightKg(new BigDecimal("3.00"));
        bid.setStatus(status);
        bid.setQrToken(UUID.randomUUID().toString());
        bid.setTrackingToken(UUID.randomUUID().toString());
        bid.setTrackingNumber("DNY" + String.format("%09d", Math.floorMod(System.nanoTime(), 1_000_000_000L)));
        return bidRepository.saveAndFlush(bid);
    }

    @Test
    void adminForcedDelivery_createsRequests() {
        UserEntity traveler = persistUser(Role.TRAVELER);
        UserEntity sender = persistUser(Role.SENDER);
        AnnouncementEntity announcement = persistAnnouncement(traveler.getId());
        BidEntity bid = persistBid(announcement.getId(), sender.getId(), BidStatus.ARRIVED);

        adminBidStatusService.changeStatus(bid.getId(), UUID.randomUUID(),
                new AdminBidStatusChangeRequest(AdminForcedBidStatus.COMPLETED, "Message WhatsApp du destinataire"));

        Optional<RatingRequestEntity> bySender = requestRepository
                .findByRaterIdAndRatedUserIdAndAnnouncementId(sender.getId(), traveler.getId(), announcement.getId());
        Optional<RatingRequestEntity> byTraveler = requestRepository
                .findByRaterIdAndRatedUserIdAndAnnouncementId(traveler.getId(), sender.getId(), announcement.getId());
        assertThat(bySender).isPresent();
        assertThat(bySender.get().getRaterRole()).isEqualTo(RatingRaterRole.SENDER);
        assertThat(bySender.get().getStatus()).isEqualTo(RatingRequestStatus.PENDING);
        assertThat(bySender.get().getBidIds()).containsExactly(bid.getId());
        assertThat(byTraveler).isPresent();
        assertThat(byTraveler.get().getRaterRole()).isEqualTo(RatingRaterRole.TRAVELER);
        assertThat(byTraveler.get().getBidIds()).containsExactly(bid.getId());
    }

    @Test
    void deliveryConfirmedEvent_twoParcelsSamePair_oneRequestPerDirection() {
        UserEntity traveler = persistUser(Role.TRAVELER);
        UserEntity sender = persistUser(Role.SENDER);
        AnnouncementEntity announcement = persistAnnouncement(traveler.getId());
        BidEntity first = persistBid(announcement.getId(), sender.getId(), BidStatus.COMPLETED);
        BidEntity second = persistBid(announcement.getId(), sender.getId(), BidStatus.COMPLETED);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        for (BidEntity bid : new BidEntity[]{first, second}) {
            tx.executeWithoutResult(s -> publisher.publishEvent(
                    new DeliveryConfirmedEvent(bid.getId(), sender.getId(), traveler.getId(), true)));
        }

        RatingRequestEntity bySender = requestRepository.findByRaterIdAndRatedUserIdAndAnnouncementId(
                sender.getId(), traveler.getId(), announcement.getId()).orElseThrow();
        assertThat(bySender.getBidIds()).containsExactlyInAnyOrder(first.getId(), second.getId());
        assertThat(requestRepository.findByBidIdAndRaterId(second.getId(), traveler.getId())).isPresent();
    }

    /** Avis posé par l'ancien écran avant l'enregistrement de la livraison : la demande naît close et liée à l'avis. */
    @Test
    void deliveryConfirmedEvent_bidAlreadyRatedByLegacyScreen_requestDoneAndLinked() {
        UserEntity traveler = persistUser(Role.TRAVELER);
        UserEntity sender = persistUser(Role.SENDER);
        AnnouncementEntity announcement = persistAnnouncement(traveler.getId());
        BidEntity bid = persistBid(announcement.getId(), sender.getId(), BidStatus.COMPLETED);
        RatingEntity rating = new RatingEntity();
        rating.setRaterId(sender.getId());
        rating.setRatedUserId(traveler.getId());
        rating.setBidId(bid.getId());
        rating.setStars(5);
        rating = ratingRepository.saveAndFlush(rating);
        TransactionTemplate tx = new TransactionTemplate(transactionManager);

        tx.executeWithoutResult(s -> publisher.publishEvent(
                new DeliveryConfirmedEvent(bid.getId(), sender.getId(), traveler.getId(), true)));

        RatingRequestEntity bySender = requestRepository.findByRaterIdAndRatedUserIdAndAnnouncementId(
                sender.getId(), traveler.getId(), announcement.getId()).orElseThrow();
        assertThat(bySender.getStatus()).isEqualTo(RatingRequestStatus.DONE);
        assertThat(bySender.getRatingId()).isEqualTo(rating.getId());
        assertThat(ratingRepository.findById(rating.getId()).orElseThrow().getRatingRequestId())
                .isEqualTo(bySender.getId());
        RatingRequestEntity byTraveler = requestRepository.findByRaterIdAndRatedUserIdAndAnnouncementId(
                traveler.getId(), sender.getId(), announcement.getId()).orElseThrow();
        assertThat(byTraveler.getStatus()).isEqualTo(RatingRequestStatus.PENDING);
    }
}
