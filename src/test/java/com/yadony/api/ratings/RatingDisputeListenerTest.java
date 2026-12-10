package com.yadony.api.ratings;

import com.yadony.api.disputes.DisputeRepository;
import com.yadony.api.disputes.events.DisputeOpenedEvent;
import com.yadony.api.disputes.events.DisputeResolvedEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Un litige ouvert met les demandes d'avis du colis en attente ; sa résolution les libère s'il n'en reste aucun. */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RatingDisputeListenerTest {

    @Mock RatingRequestRepository requestRepository;
    @Mock DisputeRepository disputeRepository;
    @Mock RatingPublicationService publicationService;
    @Mock PlatformTransactionManager transactionManager;

    private final UUID senderId = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();
    private final UUID bidId = UUID.randomUUID();

    private RatingDisputeListener listener() {
        return new RatingDisputeListener(requestRepository, disputeRepository, publicationService,
                transactionManager);
    }

    @org.junit.jupiter.api.BeforeEach
    void setUp() {
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    }

    private RatingRequestEntity request(UUID rater, UUID rated, boolean onHold, UUID... bids) {
        RatingRequestEntity r = new RatingRequestEntity();
        r.setRaterId(rater);
        r.setRatedUserId(rated);
        org.springframework.test.util.ReflectionTestUtils.setField(r, "id", UUID.randomUUID());
        r.setAnnouncementId(UUID.randomUUID());
        r.setStatus(RatingRequestStatus.DONE);
        r.setRatingId(UUID.randomUUID());
        r.setOnHold(onHold);
        r.setBidIds(new java.util.HashSet<>(Set.of(bids)));
        return r;
    }

    private DisputeResolvedEvent resolved() {
        return new DisputeResolvedEvent(UUID.randomUUID(), bidId, senderId, travelerId, "REFUND", "SENDER_NO_SHOW_CONTESTED");
    }

    @Test
    @DisplayName("litige ouvert : les demandes des deux sens passent en attente")
    void disputeOpened_putsBothDirectionsOnHold() {
        RatingRequestEntity bySender = request(senderId, travelerId, false, bidId);
        RatingRequestEntity byTraveler = request(travelerId, senderId, false, bidId);
        when(requestRepository.findAllByBidId(bidId)).thenReturn(List.of(bySender, byTraveler));

        listener().onDisputeOpened(new DisputeOpenedEvent(bidId, senderId, travelerId, "SENDER_NO_SHOW_CONTESTED"));

        assertThat(bySender.isOnHold()).isTrue();
        assertThat(byTraveler.isOnHold()).isTrue();
        verify(requestRepository).saveAll(List.of(bySender, byTraveler));
    }

    @Test
    @DisplayName("litige ouvert sur un colis sans demande : rien")
    void disputeOpened_noRequest_doesNothing() {
        when(requestRepository.findAllByBidId(bidId)).thenReturn(List.of());

        listener().onDisputeOpened(new DisputeOpenedEvent(bidId, senderId, travelerId, "SENDER_NO_SHOW_CONTESTED"));

        verify(requestRepository, never()).saveAll(any());
    }

    @Test
    @DisplayName("litige résolu, aucun autre ouvert : demandes libérées et publication tentée")
    void disputeResolved_releasesAndPublishesWhenBothDone() {
        RatingRequestEntity bySender = request(senderId, travelerId, true, bidId);
        RatingRequestEntity byTraveler = request(travelerId, senderId, true, bidId);
        when(requestRepository.findAllByBidId(bidId)).thenReturn(List.of(bySender, byTraveler));
        when(disputeRepository.existsByBidIdAndStatusNot(bidId, "RESOLVED")).thenReturn(false);
        when(requestRepository.findById(bySender.getId())).thenReturn(Optional.of(bySender));
        when(requestRepository.findById(byTraveler.getId())).thenReturn(Optional.of(byTraveler));

        listener().onDisputeResolved(resolved());

        assertThat(bySender.isOnHold()).isFalse();
        assertThat(byTraveler.isOnHold()).isFalse();
        verify(publicationService).tryPublish(bySender);
        verify(publicationService).tryPublish(byTraveler);
    }

    @Test
    @DisplayName("litige résolu mais un autre reste ouvert sur un colis de la demande : reste en attente")
    void disputeResolved_otherDisputeStillOpen_staysOnHold() {
        UUID otherBid = UUID.randomUUID();
        RatingRequestEntity bySender = request(senderId, travelerId, true, bidId, otherBid);
        RatingRequestEntity byTraveler = request(travelerId, senderId, true, bidId, otherBid);
        when(requestRepository.findAllByBidId(bidId)).thenReturn(List.of(bySender, byTraveler));
        when(disputeRepository.existsByBidIdAndStatusNot(otherBid, "RESOLVED")).thenReturn(true);

        listener().onDisputeResolved(resolved());

        assertThat(bySender.isOnHold()).isTrue();
        assertThat(byTraveler.isOnHold()).isTrue();
        verify(publicationService, never()).tryPublish(any());
    }

    @Test
    @DisplayName("un échec est journalisé et jamais propagé")
    void failure_isSwallowed() {
        when(requestRepository.findAllByBidId(bidId)).thenThrow(new IllegalStateException("base indisponible"));

        assertThatCode(() -> listener().onDisputeOpened(
                new DisputeOpenedEvent(bidId, senderId, travelerId, "SENDER_NO_SHOW_CONTESTED")))
                .doesNotThrowAnyException();
        assertThatCode(() -> listener().onDisputeResolved(resolved())).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("tryPublish lève : demandes quand même libérées, la seconde est publiée, rien n'est propagé")
    void publicationFailure_keepsReleaseAndPublishesTheOther() {
        RatingRequestEntity bySender = request(senderId, travelerId, true, bidId);
        RatingRequestEntity byTraveler = request(travelerId, senderId, true, bidId);
        when(requestRepository.findAllByBidId(bidId)).thenReturn(List.of(bySender, byTraveler));
        when(requestRepository.findById(bySender.getId())).thenReturn(Optional.of(bySender));
        when(requestRepository.findById(byTraveler.getId())).thenReturn(Optional.of(byTraveler));
        when(publicationService.tryPublish(bySender)).thenThrow(new IllegalStateException("publication KO"));

        assertThatCode(() -> listener().onDisputeResolved(resolved())).doesNotThrowAnyException();

        assertThat(bySender.isOnHold()).isFalse();
        assertThat(byTraveler.isOnHold()).isFalse();
        verify(requestRepository).saveAll(List.of(bySender, byTraveler));
        verify(publicationService).tryPublish(byTraveler);
    }

    @Test
    @DisplayName("échec de commit de la levée : journalisé, aucune publication")
    void commitFailure_isSwallowed() {
        RatingRequestEntity bySender = request(senderId, travelerId, true, bidId);
        when(requestRepository.findAllByBidId(bidId)).thenReturn(List.of(bySender));
        org.mockito.Mockito.doThrow(new org.springframework.transaction.UnexpectedRollbackException("rollback"))
                .when(transactionManager).commit(any());

        assertThatCode(() -> listener().onDisputeResolved(resolved())).doesNotThrowAnyException();
        verify(publicationService, never()).tryPublish(any());
    }
}
