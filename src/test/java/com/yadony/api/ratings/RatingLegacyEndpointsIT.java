package com.yadony.api.ratings;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** anciens endpoints ({@code POST /ratings}, {@code GET /ratings/pending}) de bout en bout (H2, vraies lignes) : forme d'origine, branchés sur les demandes d'avis. */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class RatingLegacyEndpointsIT {

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired UserRepository userRepository;
    @Autowired AnnouncementRepository announcementRepository;
    @Autowired BidRepository bidRepository;
    @Autowired RatingRequestRepository requestRepository;
    @Autowired RatingRepository ratingRepository;
    @Autowired JdbcTemplate jdbcTemplate;

    private UserEntity sender;
    private UserEntity traveler;
    private UUID announcementId;
    private UUID oldBidId;
    private UUID latestBidId;
    private RatingRequestEntity senderRequest;
    private RatingRequestEntity travelerRequest;

    @BeforeEach
    void setUp() {
        sender = persistUser("Awa", Role.SENDER);
        traveler = persistUser("Moussa", Role.TRAVELER);
        announcementId = persistTrip(traveler.getId());
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        oldBidId = persistBid(announcementId, sender.getId(), now.minusDays(2));
        latestBidId = persistBid(announcementId, sender.getId(), now.minusHours(3));
        senderRequest = persistRequest(sender.getId(), traveler.getId(), RatingRaterRole.SENDER, now.plusDays(13));
        travelerRequest = persistRequest(traveler.getId(), sender.getId(), RatingRaterRole.TRAVELER, now.plusDays(13));
    }

    private UserEntity persistUser(String first, Role role) {
        UserEntity user = new UserEntity();
        user.setFirebaseUid("rating-legacy-it-" + UUID.randomUUID());
        user.setFirstName(first);
        user.setLastName("Diallo");
        user.setStatus(UserStatus.ACTIVE);
        user.setKycStatus(KycStatus.VERIFIED);
        user.setRoles(Set.of(role));
        user.setStripeAccountStatus(StripeAccountStatus.NOT_CREATED);
        return userRepository.saveAndFlush(user);
    }

    private UUID persistTrip(UUID travelerId) {
        AnnouncementEntity a = new AnnouncementEntity();
        a.setTravelerId(travelerId);
        a.setDepartureCity("Paris");
        a.setArrivalCity("Dakar");
        a.setDepartureDate(LocalDate.now().minusDays(3));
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
        return announcementRepository.saveAndFlush(a).getId();
    }

    private UUID persistBid(UUID announcement, UUID senderId, LocalDateTime deliveredAt) {
        return persistBid(announcement, senderId, deliveredAt, BidStatus.COMPLETED, null);
    }

    private UUID persistBid(UUID announcement, UUID senderId, LocalDateTime deliveredAt, BidStatus status,
                            LocalDateTime returnedAt) {
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(announcement);
        bid.setSenderId(senderId);
        bid.setWeightKg(new BigDecimal("2.00"));
        bid.setStatus(status);
        bid.setReturnedAt(returnedAt);
        bid.setQrToken(UUID.randomUUID().toString());
        bid.setTrackingToken(UUID.randomUUID().toString());
        bid.setTrackingNumber("DNY" + String.format("%09d", Math.floorMod(System.nanoTime(), 1_000_000_000L)));
        if (deliveredAt != null) bid.markDelivered(deliveredAt);
        return bidRepository.saveAndFlush(bid).getId();
    }

    private RatingRequestEntity persistRequest(UUID raterId, UUID ratedId, RatingRaterRole role, LocalDateTime expiresAt) {
        LocalDateTime delivered = LocalDateTime.now(ZoneOffset.UTC).minusDays(1);
        RatingRequestEntity r = new RatingRequestEntity();
        r.setRaterId(raterId);
        r.setRatedUserId(ratedId);
        r.setAnnouncementId(announcementId);
        r.setRaterRole(role);
        r.setStatus(RatingRequestStatus.PENDING);
        r.setFirstDeliveredAt(delivered);
        r.setLastDeliveredAt(delivered);
        r.setExpiresAt(expiresAt);
        r.setBidIds(Set.of(oldBidId, latestBidId));
        return requestRepository.saveAndFlush(r);
    }

    private static UsernamePasswordAuthenticationToken as(UserEntity user, String role) {
        return new UsernamePasswordAuthenticationToken(user.getFirebaseUid(), null,
                List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    }

    private ResultActions legacyRate(UserEntity user, String role, String path, String body) throws Exception {
        return mockMvc.perform(post(path)
                .with(authentication(as(user, role)))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private ResultActions pending(UserEntity user, String role) throws Exception {
        return mockMvc.perform(get("/ratings/pending").with(authentication(as(user, role))));
    }

    @Test
    void legacySenderRating_onRequestBid_legacyBody_marksRequestDone_noDuplicate() throws Exception {
        legacyRate(sender, "SENDER", "/ratings",
                "{\"bidId\":\"" + oldBidId + "\",\"stars\":4,\"comment\":\"Sérieux\"}")
                .andExpect(status().isCreated())
                // Forme d'origine : exactement ces six champs, pas de champ de la file.
                .andExpect(jsonPath("$.id").isNotEmpty())
                .andExpect(jsonPath("$.ratedUserId").value(traveler.getId().toString()))
                .andExpect(jsonPath("$.bidId").value(oldBidId.toString()))
                .andExpect(jsonPath("$.stars").value(4))
                .andExpect(jsonPath("$.comment").value("Sérieux"))
                .andExpect(jsonPath("$.createdAt").isNotEmpty())
                .andExpect(jsonPath("$.length()").value(6));

        RatingRequestEntity done = requestRepository.findById(senderRequest.getId()).orElseThrow();
        assertThat(done.getStatus()).isEqualTo(RatingRequestStatus.DONE);
        List<RatingEntity> mine = ratingRepository.findAll().stream()
                .filter(r -> sender.getId().equals(r.getRaterId())).toList();
        assertThat(mine).hasSize(1);
        // L'autre partie n'a pas encore noté : double aveugle, la note reste cachée.
        assertThat(mine.get(0).getPublishedAt()).isNull();
        assertThat(mine.get(0).getTags()).isEmpty();
        assertThat(mine.get(0).getRatingRequestId()).isEqualTo(senderRequest.getId());

        // Ni l'autre colis du groupe ni la file ne permettent de noter deux fois.
        legacyRate(sender, "SENDER", "/ratings", "{\"bidId\":\"" + latestBidId + "\",\"stars\":5}")
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.type").value("https://yadony.app/errors/already-rated"));
        assertThat(ratingRepository.findAll().stream()
                .filter(r -> sender.getId().equals(r.getRaterId())).count()).isEqualTo(1);
    }

    @Test
    void legacyBothSides_publishedTogether() throws Exception {
        legacyRate(sender, "SENDER", "/ratings", "{\"bidId\":\"" + latestBidId + "\",\"stars\":5}")
                .andExpect(status().isCreated());
        legacyRate(traveler, "TRAVELER", "/ratings/traveler-to-sender",
                "{\"bidId\":\"" + latestBidId + "\",\"stars\":3,\"comment\":\"Correct\"}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.ratedUserId").value(sender.getId().toString()))
                .andExpect(jsonPath("$.length()").value(6));

        assertThat(ratingRepository.findAll().stream()
                .filter(r -> r.getRatingRequestId() != null)
                .filter(r -> r.getPublishedAt() != null)).hasSize(2);
    }

    @Test
    void pending_returnsOldestRequestInLegacyShape_then204WhenQueueEmpty() throws Exception {
        pending(sender, "SENDER")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.bidId").value(latestBidId.toString()))
                .andExpect(jsonPath("$.otherPartyId").value(traveler.getId().toString()))
                .andExpect(jsonPath("$.otherPartyName").value("Moussa D."))
                .andExpect(jsonPath("$.isTravelerRating").value(false))
                .andExpect(jsonPath("$.deliveredAt").isNotEmpty())
                .andExpect(jsonPath("$.length()").value(5));
        pending(traveler, "TRAVELER")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.isTravelerRating").value(true))
                .andExpect(jsonPath("$.otherPartyId").value(sender.getId().toString()));

        legacyRate(sender, "SENDER", "/ratings", "{\"bidId\":\"" + latestBidId + "\",\"stars\":5}")
                .andExpect(status().isCreated());
        pending(sender, "SENDER").andExpect(status().isNoContent());
    }

    @Test
    void legacySenderRating_onReturnedBid_withoutRequest_publishedImmediately_windowOnReturnedAt() throws Exception {
        UserEntity otherSender = persistUser("Fatou", Role.SENDER);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        UUID returned = persistBid(announcementId, otherSender.getId(), null, BidStatus.CANCELLED, now.minusDays(13));
        UUID returnedLate = persistBid(announcementId, otherSender.getId(), null, BidStatus.CANCELLED, now.minusDays(15));

        // Hors fenêtre : refus, même si updatedAt vient d'être touché.
        legacyRate(otherSender, "SENDER", "/ratings", "{\"bidId\":\"" + returnedLate + "\",\"stars\":3}")
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.type").value("https://yadony.app/errors/rating-window-expired"));

        legacyRate(otherSender, "SENDER", "/ratings", "{\"bidId\":\"" + returned + "\",\"stars\":3}")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.bidId").value(returned.toString()));
        RatingEntity rating = ratingRepository.findAll().stream()
                .filter(r -> otherSender.getId().equals(r.getRaterId())).findFirst().orElseThrow();
        assertThat(rating.getPublishedAt()).isNotNull();
        assertThat(rating.getRatingRequestId()).isNull();
    }

    @Test
    void legacyRating_afterDeliveryWindow_withoutRequest_422() throws Exception {
        UserEntity otherSender = persistUser("Fatou", Role.SENDER);
        UUID old = persistBid(announcementId, otherSender.getId(), LocalDateTime.now(ZoneOffset.UTC).minusDays(15));

        legacyRate(otherSender, "SENDER", "/ratings", "{\"bidId\":\"" + old + "\",\"stars\":5}")
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.type").value("https://yadony.app/errors/rating-window-expired"));
    }

    @Test
    void legacyRating_onExpiredRequest_422WindowExpired() throws Exception {
        RatingRequestEntity r = requestRepository.findById(senderRequest.getId()).orElseThrow();
        r.setStatus(RatingRequestStatus.EXPIRED);
        requestRepository.saveAndFlush(r);

        legacyRate(sender, "SENDER", "/ratings", "{\"bidId\":\"" + latestBidId + "\",\"stars\":5}")
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.type").value("https://yadony.app/errors/rating-window-expired"));
    }
}
