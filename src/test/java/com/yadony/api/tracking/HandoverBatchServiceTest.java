package com.yadony.api.tracking;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.AuditService;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.AnnouncementEntity;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Ordre du lot de remise (relecture tour 1) : verrou des colis vivants du trajet (ACCEPTED compris), puis relecture du
 * trajet, puis droit de l'appelant, puis heure hors ligne. Un ancien porteur qui attendait derrière un changement de
 * porteur est refusé : le droit se lit après le verrou, sur le trajet relu.
 */
class HandoverBatchServiceTest {

    private final AnnouncementRepository announcements = mock(AnnouncementRepository.class);
    private final BidRepository bids = mock(BidRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final TrackingActorPolicy policy = mock(TrackingActorPolicy.class);
    private final TrackingService tracking = mock(TrackingService.class);
    private final AuditService audit = mock(AuditService.class);
    private final org.springframework.context.ApplicationEventPublisher publisher =
            mock(org.springframework.context.ApplicationEventPublisher.class);
    private final HandoverBatchService service =
            new HandoverBatchService(new TripParcelBatch(announcements, bids, users, policy, tracking, audit,
                    mock(jakarta.persistence.EntityManager.class)), tracking, publisher);

    private AnnouncementEntity trip;
    private UserEntity caller;
    private BidEntity handed;

    @BeforeEach
    void setUp() {
        trip = new AnnouncementEntity();
        ReflectionTestUtils.setField(trip, "id", UUID.randomUUID());
        caller = new UserEntity();
        ReflectionTestUtils.setField(caller, "id", UUID.randomUUID());
        handed = new BidEntity();
        ReflectionTestUtils.setField(handed, "id", UUID.randomUUID());
        handed.setAnnouncementId(trip.getId());
        handed.setStatus(BidStatus.HANDED_OVER);
        when(users.findByFirebaseUid("uid")).thenReturn(Optional.of(caller));
        when(announcements.findById(trip.getId())).thenReturn(Optional.of(trip));
        when(bids.findByAnnouncementId(trip.getId())).thenReturn(List.of(handed));
        // Drapeau des magasins allumé : sinon l'endpoint n'existe pas (revue finale, point 13).
        when(policy.storesEnabled()).thenReturn(true);
    }

    @Test
    void flag_off_is_404_before_any_lock_or_read() {
        // Revue finale, point 13 : le drapeau est un vrai interrupteur, l'endpoint répond 404 drapeau éteint.
        when(policy.storesEnabled()).thenReturn(false);

        assertThatThrownBy(() -> service.handOver(trip.getId(), null, "uid"))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
        verify(bids, never()).lockByAnnouncementIdAndStatusIn(any(), any());
        verify(announcements, never()).findById(any());
        verify(tracking, never()).assertOfflineTimestampNotFuture(any(), any(), any());
    }

    @Test
    void rights_are_checked_after_the_trip_bids_are_locked_and_the_trip_is_read_again() {
        TrackingActorPolicy.ScanActor actor =
                new TrackingActorPolicy.ScanActor(caller.getId(), null, TrackingActorPolicy.ActorKind.CARRIER);
        when(policy.assertCanScan(eq(trip), eq(caller), eq(TrackingSide.DEPARTURE), anyString(), anyString()))
                .thenReturn(actor);
        when(tracking.handOverToCarrier(handed, trip, caller, actor, null))
                .thenReturn(BatchOutcome.DONE);

        assertThat(service.handOver(trip.getId(), null, "uid").handedOver()).isEqualTo(1);

        InOrder order = inOrder(bids, announcements, policy, tracking);
        order.verify(bids).lockByAnnouncementIdAndStatusIn(trip.getId(),
                EnumSet.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT));
        order.verify(announcements).findById(trip.getId());
        order.verify(policy).assertCanScan(eq(trip), eq(caller), eq(TrackingSide.DEPARTURE), anyString(), anyString());
        order.verify(tracking).assertOfflineTimestampNotFuture(null, trip.getId(), caller.getId());
        order.verify(bids).findByAnnouncementId(trip.getId());
        order.verify(tracking).handOverToCarrier(handed, trip, caller, actor, null);
    }

    @Test
    void refused_caller_writes_nothing() {
        when(policy.assertCanScan(any(), any(), any(), anyString(), anyString()))
                .thenThrow(YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden", "problem.forbidden.seul-le-voyageur-de-cette-annonce-peut-scanner"));

        assertThatThrownBy(() -> service.handOver(trip.getId(), null, "uid"))
                .isInstanceOf(YadonyBusinessException.class);

        verify(tracking, never()).handOverToCarrier(any(), any(), any(), any(), any());
        verify(audit, never()).log(anyString(), any(), anyString(), any(), anyMap());
    }

    @Test
    void future_offline_timestamp_writes_nothing() {
        LocalDateTime future = LocalDateTime.now().plusHours(1);
        when(policy.assertCanScan(any(), any(), any(), anyString(), anyString())).thenReturn(
                new TrackingActorPolicy.ScanActor(caller.getId(), null, TrackingActorPolicy.ActorKind.CREATOR));
        doThrow(YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-timestamp",
                "problem.invalid-timestamp"))
                .when(tracking).assertOfflineTimestampNotFuture(future, trip.getId(), caller.getId());

        assertThatThrownBy(() -> service.handOver(trip.getId(), future, "uid"))
                .isInstanceOf(YadonyBusinessException.class);

        verify(tracking, never()).handOverToCarrier(any(), any(), any(), any(), any());
        verify(audit, never()).log(anyString(), any(), anyString(), any(), anyMap());
    }

    @Test
    void unknown_trip_is_404() {
        UUID missing = UUID.randomUUID();
        when(announcements.findById(missing)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.handOver(missing, null, "uid"))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
        verify(tracking, never()).handOverToCarrier(any(), any(), any(), any(), any());
    }

    @Test
    void every_batch_announces_itself_once_for_external_parcels_even_without_yadony_parcel() {
        when(bids.findByAnnouncementId(trip.getId())).thenReturn(List.of());
        when(policy.assertCanScan(any(), any(), any(), anyString(), anyString())).thenReturn(
                new TrackingActorPolicy.ScanActor(caller.getId(), UUID.randomUUID(),
                        TrackingActorPolicy.ActorKind.STOREKEEPER));

        assertThat(service.handOver(trip.getId(), null, "uid").handedOver()).isZero();

        verify(publisher).publishEvent(
                new com.yadony.api.tracking.events.TripHandoverBatchEvent(trip.getId(), caller.getId()));
    }

    @Test
    void refused_batch_announces_nothing() {
        when(policy.assertCanScan(any(), any(), any(), anyString(), anyString()))
                .thenThrow(YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                        "problem.forbidden.seul-le-voyageur-de-cette-annonce-peut-scanner"));

        assertThatThrownBy(() -> service.handOver(trip.getId(), null, "uid"))
                .isInstanceOf(YadonyBusinessException.class);

        verify(publisher, never()).publishEvent(any(Object.class));
    }
}
