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
import com.yadony.api.tracking.TrackingEventEntity;
import com.yadony.api.tracking.TrackingEventRepository;
import com.yadony.api.tracking.TrackingEventType;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** {@code GET /ratings/requests} de bout en bout (H2, vraies lignes) : la file est celle de l'appelant. */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class RatingRequestControllerIT {

    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired RatingRequestRepository requestRepository;
    @Autowired TrackingEventRepository trackingEventRepository;

    private UserEntity persistUser(String first, Role role) {
        UserEntity user = new UserEntity();
        user.setFirebaseUid("rating-queue-it-" + UUID.randomUUID());
        user.setFirstName(first);
        user.setLastName("Diallo");
        user.setStatus(UserStatus.ACTIVE);
        user.setKycStatus(KycStatus.VERIFIED);
        user.setRoles(Set.of(role));
        user.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
        return userRepository.saveAndFlush(user);
    }

    private UUID persistTripAndBid(UUID travelerId, UUID senderId) {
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
        a = announcementRepository.saveAndFlush(a);
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(a.getId());
        bid.setSenderId(senderId);
        bid.setWeightKg(new BigDecimal("4.00"));
        bid.setStatus(BidStatus.COMPLETED);
        bid.setQrToken(UUID.randomUUID().toString());
        bid.setTrackingToken(UUID.randomUUID().toString());
        bid.setTrackingNumber("DNY" + String.format("%09d", Math.floorMod(System.nanoTime(), 1_000_000_000L)));
        bid = bidRepository.saveAndFlush(bid);
        // La demande est posée par l'appelant ; on renvoie l'annonce via le bid.
        return bid.getId();
    }

    private void persistRequest(UUID raterId, UUID ratedId, UUID bidId, RatingRaterRole role) {
        BidEntity bid = bidRepository.findById(bidId).orElseThrow();
        LocalDateTime delivered = LocalDateTime.now(ZoneOffset.UTC).minusDays(1);
        RatingRequestEntity r = new RatingRequestEntity();
        r.setRaterId(raterId);
        r.setRatedUserId(ratedId);
        r.setAnnouncementId(bid.getAnnouncementId());
        r.setRaterRole(role);
        r.setStatus(RatingRequestStatus.PENDING);
        r.setFirstDeliveredAt(delivered);
        r.setLastDeliveredAt(delivered);
        r.setExpiresAt(delivered.plusDays(14));
        r.setBidIds(Set.of(bidId));
        requestRepository.saveAndFlush(r);
    }

    private static UsernamePasswordAuthenticationToken as(String uid, String role) {
        return new UsernamePasswordAuthenticationToken(uid, null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    @Test
    void getRequests_onlyMine() throws Exception {
        UserEntity sender = persistUser("Awa", Role.SENDER);
        UserEntity traveler = persistUser("Moussa", Role.TRAVELER);
        UserEntity stranger = persistUser("Fatou", Role.SENDER);
        UUID bidId = persistTripAndBid(traveler.getId(), sender.getId());
        persistRequest(sender.getId(), traveler.getId(), bidId, RatingRaterRole.SENDER);

        mockMvc.perform(get("/ratings/requests").with(authentication(as(sender.getFirebaseUid(), "SENDER"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].raterRole").value("SENDER"))
                .andExpect(jsonPath("$[0].otherParty.id").value(traveler.getId().toString()))
                .andExpect(jsonPath("$[0].otherParty.displayName").value("Moussa D."))
                .andExpect(jsonPath("$[0].otherParty.identityVerified").value(true))
                .andExpect(jsonPath("$[0].trip.departureCity").value("Paris"))
                .andExpect(jsonPath("$[0].trip.arrivalCity").value("Dakar"))
                .andExpect(jsonPath("$[0].parcelCount").value(1))
                .andExpect(jsonPath("$[0].totalWeightKg").value(4.0))
                .andExpect(jsonPath("$[0].bidIds[0]").value(bidId.toString()))
                .andExpect(jsonPath("$[0].photoUrl").doesNotExist());

        // Un autre utilisateur n'y voit rien, et le voyageur ne voit pas la demande de l'expéditeur.
        mockMvc.perform(get("/ratings/requests").with(authentication(as(stranger.getFirebaseUid(), "SENDER"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        mockMvc.perform(get("/ratings/requests").with(authentication(as(traveler.getFirebaseUid(), "TRAVELER"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    private TrackingEventEntity persistEvent(UUID bidId, TrackingEventType type, String photoKey, boolean purged) {
        TrackingEventEntity e = new TrackingEventEntity();
        e.setBidId(bidId);
        e.setEventType(type);
        e.setScannedAt(LocalDateTime.now(ZoneOffset.UTC));
        e.setPhotoUrl(photoKey);
        TrackingEventEntity saved = trackingEventRepository.saveAndFlush(e);
        if (purged) {
            saved.markPhotoPurged(LocalDateTime.now(ZoneOffset.UTC));
            saved = trackingEventRepository.saveAndFlush(saved);
        }
        return saved;
    }

    @Test
    void getRequests_photoOnlyFromLiveArriveeEvent() throws Exception {
        UserEntity sender = persistUser("Awa", Role.SENDER);
        UserEntity traveler = persistUser("Moussa", Role.TRAVELER);
        UUID withPhoto = persistTripAndBid(traveler.getId(), sender.getId());
        persistRequest(sender.getId(), traveler.getId(), withPhoto, RatingRaterRole.SENDER);
        persistEvent(withPhoto, TrackingEventType.DEPART, "tracking/" + withPhoto + "/1_depart.jpg", false);
        persistEvent(withPhoto, TrackingEventType.ARRIVEE, "tracking/" + withPhoto + "/2_arrivee.jpg", false);

        mockMvc.perform(get("/ratings/requests").with(authentication(as(sender.getFirebaseUid(), "SENDER"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].photoUrl").isNotEmpty())
                .andExpect(jsonPath("$[0].photoUrl").value(org.hamcrest.Matchers.containsString("2_arrivee.jpg")));

        // Photo purgée : plus aucune URL, même si l'événement existe.
        UserEntity sender2 = persistUser("Fatou", Role.SENDER);
        UUID purged = persistTripAndBid(traveler.getId(), sender2.getId());
        persistRequest(sender2.getId(), traveler.getId(), purged, RatingRaterRole.SENDER);
        persistEvent(purged, TrackingEventType.ARRIVEE, "tracking/" + purged + "/2_arrivee.jpg", true);

        mockMvc.perform(get("/ratings/requests").with(authentication(as(sender2.getFirebaseUid(), "SENDER"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].photoUrl").doesNotExist());
    }

    @Test
    void getRequests_unauthenticated_401() throws Exception {
        mockMvc.perform(get("/ratings/requests")).andExpect(status().isUnauthorized());
    }
}
