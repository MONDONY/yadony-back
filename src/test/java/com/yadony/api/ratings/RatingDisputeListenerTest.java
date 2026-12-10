package com.yadony.api.ratings;

import com.yadony.api.disputes.DisputeRepository;
import com.yadony.api.disputes.events.DisputeOpenedEvent;
import com.yadony.api.disputes.events.DisputeResolvedEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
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
class RatingDisputeListenerTest {

    @Mock RatingRequestRepository requestRepository;
    @Mock DisputeRepository disputeRepository;
    @Mock RatingPublicationService publicationService;

    private final UUID senderId = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();
    private final UUID bidId = UUID.randomUUID();

    private RatingDisputeListener listener() {
        return new RatingDisputeListener(requestRepository, disputeRepository, publicationService);
    }

    private RatingRequestEntity request(UUID rater, UUID rated, boolean onHold, UUID... bids) {
        RatingRequestEntity r = new RatingRequestEntity();
        r.setRaterId(rater);
        r.setRatedUserId(rated);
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
}
