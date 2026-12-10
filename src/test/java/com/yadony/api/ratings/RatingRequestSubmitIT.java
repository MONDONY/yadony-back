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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** {@code POST /ratings/requests/{id}} de bout en bout (H2, vraies lignes) : soumission et double aveugle. */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class RatingRequestSubmitIT {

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
        user.setFirebaseUid("rating-submit-it-" + UUID.randomUUID());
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
        BidEntity bid = new BidEntity();
        bid.setAnnouncementId(announcement);
        bid.setSenderId(senderId);
        bid.setWeightKg(new BigDecimal("2.00"));
        bid.setStatus(BidStatus.COMPLETED);
        bid.setQrToken(UUID.randomUUID().toString());
        bid.setTrackingToken(UUID.randomUUID().toString());
        bid.setTrackingNumber("DNY" + String.format("%09d", Math.floorMod(System.nanoTime(), 1_000_000_000L)));
        bid.markDelivered(deliveredAt);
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

    private ResultActions submit(UserEntity user, String role, UUID requestId, String body) throws Exception {
        return mockMvc.perform(post("/ratings/requests/" + requestId)
                .with(authentication(as(user, role)))
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    @Test
    void submit_hiddenUntilOtherSide_thenBothPublished() throws Exception {
        String body = submit(sender, "SENDER", senderRequest.getId(),
                "{\"stars\":5,\"tags\":[\"ON_TIME\",\"GOOD_CONDITION\"],\"comment\":\"Parfait\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.published").value(false))
                .andExpect(jsonPath("$.ratingId").isNotEmpty())
                .andReturn().getResponse().getContentAsString();
        UUID senderRatingId = UUID.fromString(objectMapper.readTree(body).get("ratingId").asText());

        RatingEntity senderRating = ratingRepository.findById(senderRatingId).orElseThrow();
        assertThat(senderRating.getPublishedAt()).isNull();
        assertThat(senderRating.getBidId()).isEqualTo(latestBidId);
        assertThat(senderRating.getRatedUserId()).isEqualTo(traveler.getId());
        assertThat(senderRating.getRatingRequestId()).isEqualTo(senderRequest.getId());
        assertThat(senderRating.getTags()).containsExactly("ON_TIME", "GOOD_CONDITION");
        assertThat(senderRating.getComment()).isEqualTo("Parfait");
        RatingRequestEntity doneRequest = requestRepository.findById(senderRequest.getId()).orElseThrow();
        assertThat(doneRequest.getStatus()).isEqualTo(RatingRequestStatus.DONE);
        assertThat(doneRequest.getRatingId()).isEqualTo(senderRatingId);

        String body2 = submit(traveler, "TRAVELER", travelerRequest.getId(),
                "{\"stars\":2,\"tags\":[\"BADLY_PACKED\"]}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.published").value(true))
                .andReturn().getResponse().getContentAsString();
        UUID travelerRatingId = UUID.fromString(objectMapper.readTree(body2).get("ratingId").asText());

        assertThat(ratingRepository.findById(senderRatingId).orElseThrow().getPublishedAt()).isNotNull();
        assertThat(ratingRepository.findById(travelerRatingId).orElseThrow().getPublishedAt()).isNotNull();

        // Lecture SQL directe : sous H2 la colonne JSON du payload ne se relit pas en entité.
        List<String> actions = jdbcTemplate.queryForList(
                "SELECT action FROM audit_log WHERE entity_type = 'RATING' AND entity_id IN (?, ?)",
                String.class, senderRatingId, travelerRatingId);
        assertThat(actions).contains("RATING_CREATED", "RATING_PUBLISHED");
        assertThat(actions.stream().filter("RATING_CREATED"::equals)).hasSize(2);
        assertThat(actions.stream().filter("RATING_PUBLISHED"::equals)).hasSize(2);
    }

    @Test
    void secondSubmission_409ProblemJson() throws Exception {
        String ok = "{\"stars\":4,\"tags\":[]}";
        submit(sender, "SENDER", senderRequest.getId(), ok).andExpect(status().isOk());
        submit(sender, "SENDER", senderRequest.getId(), ok)
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.type").value("https://yadony.app/errors/rating-request-closed"));
    }

    @Test
    void otherUsersRequest_404() throws Exception {
        UserEntity stranger = persistUser("Fatou", Role.SENDER);
        submit(stranger, "SENDER", senderRequest.getId(), "{\"stars\":4,\"tags\":[]}")
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON));
        // Le voyageur ne soumet pas non plus la demande de l'expéditeur.
        submit(traveler, "TRAVELER", senderRequest.getId(), "{\"stars\":4,\"tags\":[]}")
                .andExpect(status().isNotFound());
        // Demande inexistante : même réponse.
        submit(sender, "SENDER", UUID.randomUUID(), "{\"stars\":4,\"tags\":[]}")
                .andExpect(status().isNotFound());
        assertThat(requestRepository.findById(senderRequest.getId()).orElseThrow().getStatus())
                .isEqualTo(RatingRequestStatus.PENDING);
    }

    @Test
    void expiredRequest_409() throws Exception {
        RatingRequestEntity r = requestRepository.findById(senderRequest.getId()).orElseThrow();
        r.setExpiresAt(LocalDateTime.now(ZoneOffset.UTC).minusMinutes(1));
        requestRepository.saveAndFlush(r);

        submit(sender, "SENDER", senderRequest.getId(), "{\"stars\":4,\"tags\":[]}")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.type").value("https://yadony.app/errors/rating-request-closed"));
    }

    @Test
    void twoStarsWithoutNegativeTag_422() throws Exception {
        submit(sender, "SENDER", senderRequest.getId(), "{\"stars\":2,\"tags\":[\"ON_TIME\"]}")
                .andExpect(status().isUnprocessableEntity())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.type").value("https://yadony.app/errors/rating-tags-invalid"));
        // Code d'un autre rôle.
        submit(sender, "SENDER", senderRequest.getId(), "{\"stars\":5,\"tags\":[\"WELL_PACKED\"]}")
                .andExpect(status().isUnprocessableEntity());
        assertThat(requestRepository.findById(senderRequest.getId()).orElseThrow().getStatus())
                .isEqualTo(RatingRequestStatus.PENDING);
    }

    @Test
    void invalidBody_422Validation() throws Exception {
        submit(sender, "SENDER", senderRequest.getId(), "{\"stars\":6,\"tags\":[]}")
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.type").value("https://yadony.app/errors/validation"));
        submit(sender, "SENDER", senderRequest.getId(), "{\"stars\":4}")
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.type").value("https://yadony.app/errors/validation"));
        assertThat(requestRepository.findById(senderRequest.getId()).orElseThrow().getStatus())
                .isEqualTo(RatingRequestStatus.PENDING);
    }

    @Test
    void unauthenticated_401() throws Exception {
        mockMvc.perform(post("/ratings/requests/" + senderRequest.getId())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"stars\":4,\"tags\":[]}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void parallelSubmissions_onlyOneRating() throws Exception {
        String ok = "{\"stars\":4,\"tags\":[]}";
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Callable<Integer> call = () -> {
            start.await();
            return submit(sender, "SENDER", senderRequest.getId(), ok).andReturn().getResponse().getStatus();
        };
        List<Future<Integer>> futures = new ArrayList<>();
        try {
            futures.add(pool.submit(call));
            futures.add(pool.submit(call));
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> f : futures) statuses.add(f.get());
            assertThat(statuses).containsExactlyInAnyOrder(200, 409);
        } finally {
            pool.shutdownNow();
        }
        long count = ratingRepository.findAll().stream()
                .filter(r -> senderRequest.getId().equals(r.getRatingRequestId())).count();
        assertThat(count).isEqualTo(1);
    }
}
