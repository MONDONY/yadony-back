package com.yadony.api.ratings;

import com.yadony.api.common.AuditService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RatingPublicationServiceTest {

    @Mock RatingRequestRepository requestRepository;
    @Mock RatingRepository ratingRepository;
    @Mock RatingService ratingService;
    @Mock AuditService auditService;

    @InjectMocks RatingPublicationService service;

    private static final UUID SENDER = UUID.randomUUID();
    private static final UUID TRAVELER = UUID.randomUUID();
    private static final UUID ANNOUNCEMENT = UUID.randomUUID();

    private static RatingRequestEntity request(UUID rater, UUID rated, RatingRequestStatus status) {
        RatingRequestEntity r = new RatingRequestEntity();
        ReflectionTestUtils.setField(r, "id", UUID.randomUUID());
        r.setRaterId(rater);
        r.setRatedUserId(rated);
        r.setAnnouncementId(ANNOUNCEMENT);
        r.setStatus(status);
        r.setExpiresAt(LocalDateTime.now(java.time.ZoneOffset.UTC).plusDays(5));
        return r;
    }

    private RatingEntity rating(RatingRequestEntity r) {
        RatingEntity rating = new RatingEntity();
        ReflectionTestUtils.setField(rating, "id", UUID.randomUUID());
        rating.setRaterId(r.getRaterId());
        rating.setRatedUserId(r.getRatedUserId());
        rating.setRatingRequestId(r.getId());
        r.setRatingId(rating.getId());
        lenient().when(ratingRepository.findById(rating.getId())).thenReturn(Optional.of(rating));
        return rating;
    }

    private void mirror(RatingRequestEntity mirror) {
        when(requestRepository.findByRaterIdAndRatedUserIdAndAnnouncementId(TRAVELER, SENDER, ANNOUNCEMENT))
                .thenReturn(Optional.ofNullable(mirror));
    }

    @Test
    void mirrorDone_publishesBoth_andRecalculatesBothAverages() {
        RatingRequestEntity mine = request(SENDER, TRAVELER, RatingRequestStatus.DONE);
        RatingRequestEntity theirs = request(TRAVELER, SENDER, RatingRequestStatus.DONE);
        RatingEntity myRating = rating(mine);
        RatingEntity theirRating = rating(theirs);
        mirror(theirs);

        assertThat(service.tryPublish(mine)).isTrue();

        assertThat(myRating.getPublishedAt()).isNotNull();
        assertThat(theirRating.getPublishedAt()).isNotNull();
        verify(ratingService).recalculateAverageRating(TRAVELER);
        verify(ratingService).recalculateAverageRating(SENDER);
        verify(auditService).log(eq("RATING"), eq(myRating.getId()), eq("RATING_PUBLISHED"), any(), anyMap());
        verify(auditService).log(eq("RATING"), eq(theirRating.getId()), eq("RATING_PUBLISHED"), any(), anyMap());
    }

    @Test
    void mirrorDone_alreadyPublishedRating_notRepublished() {
        RatingRequestEntity mine = request(SENDER, TRAVELER, RatingRequestStatus.DONE);
        RatingRequestEntity theirs = request(TRAVELER, SENDER, RatingRequestStatus.DONE);
        RatingEntity myRating = rating(mine);
        RatingEntity theirRating = rating(theirs);
        LocalDateTime earlier = LocalDateTime.of(2026, 1, 1, 0, 0);
        theirRating.setPublishedAt(earlier);
        mirror(theirs);

        assertThat(service.tryPublish(mine)).isTrue();

        assertThat(myRating.getPublishedAt()).isNotNull();
        assertThat(theirRating.getPublishedAt()).isEqualTo(earlier);
        verify(auditService, times(1)).log(eq("RATING"), any(), eq("RATING_PUBLISHED"), any(), anyMap());
    }

    @Test
    void mirrorPending_keepsHidden() {
        RatingRequestEntity mine = request(SENDER, TRAVELER, RatingRequestStatus.DONE);
        RatingEntity myRating = rating(mine);
        mirror(request(TRAVELER, SENDER, RatingRequestStatus.PENDING));

        assertThat(service.tryPublish(mine)).isFalse();

        assertThat(myRating.getPublishedAt()).isNull();
        verify(ratingService, never()).recalculateAverageRating(any());
        verify(auditService, never()).log(any(), any(), eq("RATING_PUBLISHED"), any(), anyMap());
    }

    @Test
    void mirrorExpired_publishes() {
        RatingRequestEntity mine = request(SENDER, TRAVELER, RatingRequestStatus.DONE);
        RatingEntity myRating = rating(mine);
        RatingRequestEntity theirs = request(TRAVELER, SENDER, RatingRequestStatus.EXPIRED);
        theirs.setExpiresAt(LocalDateTime.now(java.time.ZoneOffset.UTC).minusDays(1));
        mirror(theirs);

        assertThat(service.tryPublish(mine)).isTrue();

        assertThat(myRating.getPublishedAt()).isNotNull();
        verify(ratingService).recalculateAverageRating(TRAVELER);
        verify(ratingService).recalculateAverageRating(SENDER);
        verify(auditService, times(1)).log(eq("RATING"), any(), eq("RATING_PUBLISHED"), any(), anyMap());
    }

    @Test
    void mirrorPendingButPastExpiry_publishes() {
        RatingRequestEntity mine = request(SENDER, TRAVELER, RatingRequestStatus.DONE);
        RatingEntity myRating = rating(mine);
        RatingRequestEntity theirs = request(TRAVELER, SENDER, RatingRequestStatus.PENDING);
        theirs.setExpiresAt(LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(1));
        mirror(theirs);

        assertThat(service.tryPublish(mine)).isTrue();

        assertThat(myRating.getPublishedAt()).isNotNull();
        verify(auditService, times(1)).log(eq("RATING"), eq(myRating.getId()), eq("RATING_PUBLISHED"), any(), anyMap());
    }

    @Test
    void mirrorAbsent_publishes() {
        RatingRequestEntity mine = request(SENDER, TRAVELER, RatingRequestStatus.DONE);
        RatingEntity myRating = rating(mine);
        mirror(null);

        assertThat(service.tryPublish(mine)).isTrue();

        assertThat(myRating.getPublishedAt()).isNotNull();
        verify(ratingService).recalculateAverageRating(TRAVELER);
        verify(ratingService).recalculateAverageRating(SENDER);
    }

    @Test
    void onHold_keepsHidden() {
        RatingRequestEntity mine = request(SENDER, TRAVELER, RatingRequestStatus.DONE);
        RatingEntity myRating = rating(mine);
        RatingRequestEntity theirs = request(TRAVELER, SENDER, RatingRequestStatus.DONE);
        RatingEntity theirRating = rating(theirs);
        theirs.setOnHold(true);
        mirror(theirs);

        assertThat(service.tryPublish(mine)).isFalse();
        assertThat(myRating.getPublishedAt()).isNull();
        assertThat(theirRating.getPublishedAt()).isNull();

        // Et la demande elle-même en suspens : rien non plus.
        theirs.setOnHold(false);
        mine.setOnHold(true);
        assertThat(service.tryPublish(mine)).isFalse();
        assertThat(myRating.getPublishedAt()).isNull();
        verify(ratingService, never()).recalculateAverageRating(any());
    }

    @Test
    void notDone_keepsHidden() {
        RatingRequestEntity mine = request(SENDER, TRAVELER, RatingRequestStatus.PENDING);
        assertThat(service.tryPublish(mine)).isFalse();
        verify(ratingService, never()).recalculateAverageRating(any());
    }

    @Test
    void forcePublish_publishesOwnRatingUnlessOnHold() {
        RatingRequestEntity mine = request(SENDER, TRAVELER, RatingRequestStatus.DONE);
        RatingEntity myRating = rating(mine);

        mine.setOnHold(true);
        service.forcePublish(mine);
        assertThat(myRating.getPublishedAt()).isNull();

        mine.setOnHold(false);
        service.forcePublish(mine);
        assertThat(myRating.getPublishedAt()).isNotNull();
        verify(ratingService).recalculateAverageRating(TRAVELER);
        verify(auditService).log(eq("RATING"), eq(myRating.getId()), eq("RATING_PUBLISHED"), any(), anyMap());
    }

    @Test
    void forcePublish_withoutRating_noop() {
        RatingRequestEntity mine = request(SENDER, TRAVELER, RatingRequestStatus.EXPIRED);
        service.forcePublish(mine);
        verify(ratingService, never()).recalculateAverageRating(any());
    }
}
