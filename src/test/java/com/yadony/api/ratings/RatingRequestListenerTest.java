package com.yadony.api.ratings;

import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RatingRequestListenerTest {

    @Mock RatingRequestService service;
    @Mock BidRepository bidRepository;

    private DeliveryConfirmedEvent event(UUID bidId) {
        return new DeliveryConfirmedEvent(bidId, UUID.randomUUID(), UUID.randomUUID());
    }

    @Test
    @DisplayName("utilise la date de livraison du colis quand elle est posée")
    void usesBidDeliveredAt() {
        UUID bidId = UUID.randomUUID();
        BidEntity bid = new BidEntity();
        LocalDateTime at = LocalDateTime.of(2026, 12, 1, 9, 0);
        bid.markDelivered(at);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(bid));
        RatingRequestListener listener = new RatingRequestListener(service, bidRepository);

        listener.onDeliveryConfirmed(event(bidId));

        verify(service).recordDelivery(bidId, at);
    }

    @Test
    @DisplayName("sans date posée (DeliveredAtListener pas encore passé) : maintenant, en UTC")
    void fallsBackToNow() {
        UUID bidId = UUID.randomUUID();
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(new BidEntity()));
        RatingRequestListener listener = new RatingRequestListener(service, bidRepository);
        LocalDateTime before = LocalDateTime.now(java.time.ZoneOffset.UTC);

        listener.onDeliveryConfirmed(event(bidId));

        org.mockito.ArgumentCaptor<LocalDateTime> at = org.mockito.ArgumentCaptor.forClass(LocalDateTime.class);
        verify(service).recordDelivery(eq(bidId), at.capture());
        assertThat(at.getValue()).isBetween(before, LocalDateTime.now(java.time.ZoneOffset.UTC));
    }

    @Test
    @DisplayName("colis introuvable : rien")
    void unknownBid_doesNothing() {
        UUID bidId = UUID.randomUUID();
        when(bidRepository.findById(bidId)).thenReturn(Optional.empty());

        new RatingRequestListener(service, bidRepository).onDeliveryConfirmed(event(bidId));

        verify(service, never()).recordDelivery(any(), any());
    }

    @Test
    @DisplayName("deux livraisons simultanées de la même paire : l'unicité refuse la 2e, on relit et on complète")
    void uniqueViolation_isRetriedOnce() {
        UUID bidId = UUID.randomUUID();
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(new BidEntity()));
        when(service.recordDelivery(eq(bidId), any()))
                .thenThrow(new DataIntegrityViolationException("uq_rating_requests_triple"))
                .thenReturn(List.of());

        new RatingRequestListener(service, bidRepository).onDeliveryConfirmed(event(bidId));

        verify(service, times(2)).recordDelivery(eq(bidId), any());
    }

    @Test
    @DisplayName("verrou en échec : rejoué comme une violation d'unicité")
    void lockFailure_isRetriedOnce() {
        UUID bidId = UUID.randomUUID();
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(new BidEntity()));
        when(service.recordDelivery(eq(bidId), any()))
                .thenThrow(new PessimisticLockingFailureException("lock timeout"))
                .thenReturn(List.of());

        new RatingRequestListener(service, bidRepository).onDeliveryConfirmed(event(bidId));

        verify(service, times(2)).recordDelivery(eq(bidId), any());
    }

    @Test
    @DisplayName("échec au 2e essai : journalisé, jamais propagé")
    void persistentFailure_isLoggedNotPropagated() {
        UUID bidId = UUID.randomUUID();
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(new BidEntity()));
        when(service.recordDelivery(eq(bidId), any())).thenThrow(new DataIntegrityViolationException("x"));
        RatingRequestListener listener = new RatingRequestListener(service, bidRepository);

        assertThatCode(() -> listener.onDeliveryConfirmed(event(bidId))).doesNotThrowAnyException();
        verify(service, times(2)).recordDelivery(eq(bidId), any());
    }

    @Test
    @DisplayName("autre exception : journalisée, jamais propagée, pas de rejeu")
    void otherException_isLoggedNotPropagated() {
        UUID bidId = UUID.randomUUID();
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(new BidEntity()));
        when(service.recordDelivery(eq(bidId), any())).thenThrow(new IllegalStateException("boom"));
        RatingRequestListener listener = new RatingRequestListener(service, bidRepository);

        assertThatCode(() -> listener.onDeliveryConfirmed(event(bidId))).doesNotThrowAnyException();
        verify(service, times(1)).recordDelivery(eq(bidId), any());
    }
}
