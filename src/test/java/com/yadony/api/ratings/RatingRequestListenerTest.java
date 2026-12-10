package com.yadony.api.ratings;

import com.yadony.api.ratings.events.RatingRequestsCreatedEvent;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RatingRequestListenerTest {

    @Mock RatingRequestService service;
    @Mock ApplicationEventPublisher publisher;

    private DeliveryConfirmedEvent event(UUID bidId) {
        return new DeliveryConfirmedEvent(bidId, UUID.randomUUID(), UUID.randomUUID());
    }

    @Test
    @DisplayName("la livraison est enregistrée par le service, qui lit lui-même le colis et sa date")
    void delegatesToServiceWithBidIdOnly() {
        UUID bidId = UUID.randomUUID();

        new RatingRequestListener(service, publisher).onDeliveryConfirmed(event(bidId));

        verify(service).recordDelivery(bidId);
    }

    @Test
    @DisplayName("l'écouteur n'ouvre pas de transaction propre (le service a la sienne)")
    void listenerHasNoTransactionOfItsOwn() throws NoSuchMethodException {
        var method = RatingRequestListener.class.getMethod("onDeliveryConfirmed", DeliveryConfirmedEvent.class);
        assertThat(method.getAnnotation(org.springframework.transaction.annotation.Transactional.class)).isNull();
        assertThat(RatingRequestListener.class
                .getAnnotation(org.springframework.transaction.annotation.Transactional.class)).isNull();
    }

    @Test
    @DisplayName("deux livraisons simultanées de la même paire : l'unicité refuse la 2e, on relit et on complète")
    void uniqueViolation_isRetriedOnce() {
        UUID bidId = UUID.randomUUID();
        when(service.recordDelivery(bidId))
                .thenThrow(new DataIntegrityViolationException("uq_rating_requests_triple"))
                .thenReturn(List.of());

        new RatingRequestListener(service, publisher).onDeliveryConfirmed(event(bidId));

        verify(service, times(2)).recordDelivery(bidId);
    }

    @Test
    @DisplayName("verrou en échec : rejoué comme une violation d'unicité")
    void lockFailure_isRetriedOnce() {
        UUID bidId = UUID.randomUUID();
        when(service.recordDelivery(bidId))
                .thenThrow(new PessimisticLockingFailureException("lock timeout"))
                .thenReturn(List.of());

        new RatingRequestListener(service, publisher).onDeliveryConfirmed(event(bidId));

        verify(service, times(2)).recordDelivery(bidId);
    }

    @Test
    @DisplayName("échec au 2e essai : journalisé, jamais propagé")
    void persistentFailure_isLoggedNotPropagated() {
        UUID bidId = UUID.randomUUID();
        when(service.recordDelivery(bidId)).thenThrow(new DataIntegrityViolationException("x"));
        RatingRequestListener listener = new RatingRequestListener(service, publisher);

        assertThatCode(() -> listener.onDeliveryConfirmed(event(bidId))).doesNotThrowAnyException();
        verify(service, times(2)).recordDelivery(bidId);
    }

    @Test
    @DisplayName("autre exception : journalisée, jamais propagée, pas de rejeu")
    void otherException_isLoggedNotPropagated() {
        UUID bidId = UUID.randomUUID();
        when(service.recordDelivery(bidId)).thenThrow(new IllegalStateException("boom"));
        RatingRequestListener listener = new RatingRequestListener(service, publisher);

        assertThatCode(() -> listener.onDeliveryConfirmed(event(bidId))).doesNotThrowAnyException();
        verify(service, times(1)).recordDelivery(bidId);
    }

    private static DeliveryConfirmedEvent travelerScan(UUID bidId, UUID senderId, UUID travelerId) {
        return new DeliveryConfirmedEvent(bidId, senderId, travelerId, true);
    }

    @Test
    @DisplayName("demandes créées : l'événement RatingRequestsCreatedEvent part, avec le drapeau du scan voyageur")
    void publishesRatingRequestsCreatedAfterRecordDelivery() {
        UUID bidId = UUID.randomUUID();
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        when(service.recordDelivery(bidId)).thenReturn(requestsOf(senderId, travelerId,
                RatingRequestStatus.PENDING, false));

        new RatingRequestListener(service, publisher)
                .onDeliveryConfirmed(new DeliveryConfirmedEvent(bidId, senderId, travelerId, false));

        org.mockito.ArgumentCaptor<RatingRequestsCreatedEvent> captor =
                org.mockito.ArgumentCaptor.forClass(RatingRequestsCreatedEvent.class);
        verify(publisher).publishEvent(captor.capture());
        assertThat(captor.getValue()).isEqualTo(new RatingRequestsCreatedEvent(bidId, senderId, travelerId, false));
    }

    @Test
    @DisplayName("scan du voyageur : le drapeau confirmedByTraveler est transmis")
    void publishesConfirmedByTravelerFlag() {
        UUID bidId = UUID.randomUUID();
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        when(service.recordDelivery(bidId)).thenReturn(requestsOf(senderId, travelerId,
                RatingRequestStatus.PENDING, false));

        new RatingRequestListener(service, publisher)
                .onDeliveryConfirmed(travelerScan(bidId, senderId, travelerId));

        verify(publisher).publishEvent(new RatingRequestsCreatedEvent(bidId, senderId, travelerId, true));
    }

    @Test
    @DisplayName("aucune demande créée (colis ou trajet introuvable) : pas d'événement")
    void noRequests_noEvent() {
        UUID bidId = UUID.randomUUID();
        when(service.recordDelivery(bidId)).thenReturn(List.of());

        new RatingRequestListener(service, publisher).onDeliveryConfirmed(event(bidId));

        verifyNoInteractions(publisher);
    }

    @Test
    @DisplayName("échec de la création : pas d'événement, donc pas de push")
    void failure_noEvent() {
        UUID bidId = UUID.randomUUID();
        when(service.recordDelivery(bidId)).thenThrow(new IllegalStateException("boom"));

        new RatingRequestListener(service, publisher).onDeliveryConfirmed(event(bidId));

        verifyNoInteractions(publisher);
    }

    @Test
    @DisplayName("réussite au 2e essai : un seul événement")
    void retrySuccess_publishesOnce() {
        UUID bidId = UUID.randomUUID();
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        when(service.recordDelivery(bidId))
                .thenThrow(new DataIntegrityViolationException("uq"))
                .thenReturn(requestsOf(senderId, travelerId, RatingRequestStatus.PENDING, false));

        new RatingRequestListener(service, publisher)
                .onDeliveryConfirmed(new DeliveryConfirmedEvent(bidId, senderId, travelerId));

        verify(publisher, times(1)).publishEvent(any(RatingRequestsCreatedEvent.class));
    }

    private static List<RatingRequestEntity> requestsOf(UUID senderId, UUID travelerId,
                                                        RatingRequestStatus travelerStatus, boolean travelerOnHold) {
        RatingRequestEntity senderRequest = new RatingRequestEntity();
        senderRequest.setRaterId(senderId);
        senderRequest.setRatedUserId(travelerId);
        senderRequest.setStatus(RatingRequestStatus.PENDING);
        RatingRequestEntity travelerRequest = new RatingRequestEntity();
        travelerRequest.setRaterId(travelerId);
        travelerRequest.setRatedUserId(senderId);
        travelerRequest.setStatus(travelerStatus);
        travelerRequest.setOnHold(travelerOnHold);
        return List.of(senderRequest, travelerRequest);
    }

    @Test
    @DisplayName("demande du voyageur déjà DONE (avis déjà donné pour ce trajet) : pas d'événement")
    void travelerRequestAlreadyDone_noEvent() {
        UUID bidId = UUID.randomUUID();
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        when(service.recordDelivery(bidId)).thenReturn(requestsOf(senderId, travelerId,
                RatingRequestStatus.DONE, false));

        new RatingRequestListener(service, publisher)
                .onDeliveryConfirmed(new DeliveryConfirmedEvent(bidId, senderId, travelerId));

        verifyNoInteractions(publisher);
    }

    @Test
    @DisplayName("demande du voyageur en pause pour litige : pas d'événement")
    void travelerRequestOnHold_noEvent() {
        UUID bidId = UUID.randomUUID();
        UUID senderId = UUID.randomUUID();
        UUID travelerId = UUID.randomUUID();
        when(service.recordDelivery(bidId)).thenReturn(requestsOf(senderId, travelerId,
                RatingRequestStatus.PENDING, true));

        new RatingRequestListener(service, publisher)
                .onDeliveryConfirmed(new DeliveryConfirmedEvent(bidId, senderId, travelerId));

        verifyNoInteractions(publisher);
    }

    @Test
    @DisplayName("l'événement est écouté après commit, même hors transaction")
    void listenerIsAfterCommitWithFallback() throws NoSuchMethodException {
        var ann = RatingRequestListener.class.getMethod("onDeliveryConfirmed", DeliveryConfirmedEvent.class)
                .getAnnotation(org.springframework.transaction.event.TransactionalEventListener.class);
        assertThat(ann.phase()).isEqualTo(org.springframework.transaction.event.TransactionPhase.AFTER_COMMIT);
        assertThat(ann.fallbackExecution()).isTrue();
    }
}
