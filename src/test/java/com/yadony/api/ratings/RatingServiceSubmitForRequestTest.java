package com.yadony.api.ratings;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.cancellation.CancellationRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.BlockVisibility;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.ratings.dto.RatingSubmitResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Chemin interne {@code submitForRequest(request, ...)} : choix du colis, contournement des cases, concurrence. */
@ExtendWith(MockitoExtension.class)
class RatingServiceSubmitForRequestTest {

    @Mock RatingRepository ratingRepository;
    @Mock BidRepository bidRepository;
    @Mock AnnouncementRepository announcementRepository;
    @Mock UserRepository userRepository;
    @Mock CancellationRepository cancellationRepository;
    @Mock AuditService auditService;
    @Mock ApplicationEventPublisher eventPublisher;
    @Mock BlockVisibility blockVisibility;
    @Mock RatingRequestRepository requestRepository;
    @Mock RatingTagPolicy tagPolicy;
    @Mock RatingPublicationService publicationService;
    @Mock RatingRequestQueryService requestQueryService;

    RatingService service;

    private static final UUID RATER = UUID.randomUUID();
    private static final UUID RATED = UUID.randomUUID();
    private RatingRequestEntity request;

    @BeforeEach
    void setUp() {
        service = new RatingService(ratingRepository, bidRepository, announcementRepository, userRepository,
                cancellationRepository, auditService, eventPublisher, blockVisibility, requestRepository,
                tagPolicy, publicationService, requestQueryService);
        request = new RatingRequestEntity();
        ReflectionTestUtils.setField(request, "id", UUID.randomUUID());
        request.setRaterId(RATER);
        request.setRatedUserId(RATED);
        request.setAnnouncementId(UUID.randomUUID());
        request.setRaterRole(RatingRaterRole.SENDER);
        request.setStatus(RatingRequestStatus.PENDING);
        request.setExpiresAt(LocalDateTime.now(ZoneOffset.UTC).plusDays(3));
    }

    private static BidEntity bid(LocalDateTime deliveredAt, LocalDateTime updatedAt) {
        BidEntity b = new BidEntity();
        ReflectionTestUtils.setField(b, "id", UUID.randomUUID());
        if (deliveredAt != null) b.markDelivered(deliveredAt);
        ReflectionTestUtils.setField(b, "updatedAt", updatedAt);
        return b;
    }

    private void pending() {
        when(requestRepository.findStatusById(request.getId())).thenReturn(Optional.of(RatingRequestStatus.PENDING));
    }

    @Test
    void legacyPath_skipsTagPolicy_andPicksLatestDelivery_tieBrokenByUpdatedAt() {
        LocalDateTime t = LocalDateTime.of(2026, 12, 1, 10, 0);
        BidEntity older = bid(t.minusDays(1), t.plusDays(5));
        BidEntity tieOld = bid(t, t);
        BidEntity tieNew = bid(t, t.plusHours(1));
        BidEntity undelivered = bid(null, t.plusDays(9));
        request.setBidIds(Set.of(older.getId(), tieOld.getId(), tieNew.getId(), undelivered.getId()));
        pending();
        when(bidRepository.findAllById(request.getBidIds())).thenReturn(List.of(older, tieOld, undelivered, tieNew));
        when(publicationService.tryPublish(request)).thenReturn(false);

        RatingSubmitResponse res = service.submitForRequest(request, RATER, 1, List.of(), "  ", false);

        verify(tagPolicy, never()).validate(any(), anyInt(), any());
        ArgumentCaptor<RatingEntity> saved = ArgumentCaptor.forClass(RatingEntity.class);
        verify(ratingRepository).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getBidId()).isEqualTo(tieNew.getId());
        assertThat(saved.getValue().getComment()).isNull();
        assertThat(saved.getValue().getPublishedAt()).isNull();
        assertThat(request.getStatus()).isEqualTo(RatingRequestStatus.DONE);
        assertThat(res.published()).isFalse();
    }

    @Test
    void otherRater_404() {
        assertThatThrownBy(() -> service.submitForRequest(request, UUID.randomUUID(), 4, List.of(), null, true))
                .isInstanceOf(YadonyBusinessException.class)
                .extracting(e -> ((YadonyBusinessException) e).getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void statusChangedConcurrently_409() {
        // L'entité dit PENDING mais la base dit DONE : une autre soumission vient de passer.
        when(requestRepository.findStatusById(request.getId())).thenReturn(Optional.of(RatingRequestStatus.DONE));
        assertThatThrownBy(() -> service.submitForRequest(request, RATER, 4, List.of(), null, true))
                .isInstanceOf(YadonyBusinessException.class)
                .extracting(e -> ((YadonyBusinessException) e).getErrorCode()).isEqualTo("rating-request-closed");
        verify(ratingRepository, never()).saveAndFlush(any());
    }

    @Test
    void uniqueIndexViolation_409() {
        BidEntity b = bid(LocalDateTime.now(ZoneOffset.UTC), LocalDateTime.now(ZoneOffset.UTC));
        request.setBidIds(Set.of(b.getId()));
        pending();
        when(bidRepository.findAllById(request.getBidIds())).thenReturn(List.of(b));
        // Nom de contrainte en majuscules, comme le rend H2.
        when(ratingRepository.saveAndFlush(any())).thenThrow(new DataIntegrityViolationException("could not execute",
                new org.hibernate.exception.ConstraintViolationException("dup", null, "PUBLIC.UQ_RATINGS_RATING_REQUEST")));

        assertThatThrownBy(() -> service.submitForRequest(request, RATER, 4, List.of(), null, true))
                .isInstanceOf(YadonyBusinessException.class)
                .extracting(e -> ((YadonyBusinessException) e).getStatus()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(request.getStatus()).isEqualTo(RatingRequestStatus.PENDING);
        verify(publicationService, never()).tryPublish(any());
    }

    @Test
    void perBidRaterIndexViolation_409() {
        // Un avis du noteur existe déjà sur ce colis (ancien écran) : même 409 que « une note par demande ».
        BidEntity b = bid(LocalDateTime.now(ZoneOffset.UTC), LocalDateTime.now(ZoneOffset.UTC));
        request.setBidIds(Set.of(b.getId()));
        pending();
        when(bidRepository.findAllById(request.getBidIds())).thenReturn(List.of(b));
        when(ratingRepository.saveAndFlush(any())).thenThrow(new DataIntegrityViolationException("could not execute",
                new org.hibernate.exception.ConstraintViolationException("dup", null, "PUBLIC.IDX_RATINGS_BID_RATER")));

        assertThatThrownBy(() -> service.submitForRequest(request, RATER, 4, List.of(), null, true))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> {
                    assertThat(((YadonyBusinessException) e).getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(((YadonyBusinessException) e).getErrorCode()).isEqualTo("rating-request-closed");
                });
        assertThat(request.getStatus()).isEqualTo(RatingRequestStatus.PENDING);
        verify(publicationService, never()).tryPublish(any());
    }

    @Test
    void otherIntegrityViolation_rethrown() {
        BidEntity b = bid(LocalDateTime.now(ZoneOffset.UTC), LocalDateTime.now(ZoneOffset.UTC));
        request.setBidIds(Set.of(b.getId()));
        pending();
        when(bidRepository.findAllById(request.getBidIds())).thenReturn(List.of(b));
        DataIntegrityViolationException fk = new DataIntegrityViolationException("could not execute",
                new org.hibernate.exception.ConstraintViolationException("fk", null, "fk_ratings_rated_user"));
        when(ratingRepository.saveAndFlush(any())).thenThrow(fk);

        assertThatThrownBy(() -> service.submitForRequest(request, RATER, 4, List.of(), null, true)).isSameAs(fk);
        assertThat(request.getStatus()).isEqualTo(RatingRequestStatus.PENDING);
    }

    @Test
    void violates_readsConstraintNameOrMessage_caseInsensitive() {
        assertThat(RatingService.violates(new DataIntegrityViolationException("x",
                new RuntimeException("Unique index or primary key violation: \"PUBLIC.UQ_RATINGS_RATING_REQUEST ON ...\"")),
                "uq_ratings_rating_request")).isTrue();
        assertThat(RatingService.violates(new DataIntegrityViolationException("x",
                new org.hibernate.exception.ConstraintViolationException("dup", null, "uq_ratings_rating_request")),
                "uq_ratings_rating_request")).isTrue();
        assertThat(RatingService.violates(new DataIntegrityViolationException("null value in column stars"),
                "uq_ratings_rating_request")).isFalse();
    }

    @Test
    void lockIsScopedToRater() {
        BidEntity b = bid(LocalDateTime.now(ZoneOffset.UTC), LocalDateTime.now(ZoneOffset.UTC));
        request.setBidIds(Set.of(b.getId()));
        pending();
        when(bidRepository.findAllById(request.getBidIds())).thenReturn(List.of(b));
        service.submitForRequest(request, RATER, 4, List.of(), null, true);
        verify(requestRepository).lockByIdAndRaterId(request.getId(), RATER);
    }

    @Test
    void noLiveBidInGroup_409RequestClosed() {
        // Tous les colis de la demande ont été supprimés depuis la livraison : rien à noter, pas un 500.
        pending();
        when(bidRepository.findAllById(request.getBidIds())).thenReturn(List.of());
        assertThatThrownBy(() -> service.submitForRequest(request, RATER, 4, List.of(), null, true))
                .isInstanceOf(YadonyBusinessException.class)
                .satisfies(e -> {
                    assertThat(((YadonyBusinessException) e).getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(((YadonyBusinessException) e).getErrorCode()).isEqualTo("rating-request-closed");
                });
        verify(ratingRepository, never()).saveAndFlush(any());
    }
}
