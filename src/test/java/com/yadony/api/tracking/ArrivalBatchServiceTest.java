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
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * « Je suis arrivé » : avec magasin d'arrivée, même ordre que le lot du passage 2 (verrou des colis, trajet relu,
 * droit du côté de l'arrivée, heure hors ligne, puis les colis) ; sans magasin, l'arrivée de {@code mark-arrived}, sans
 * verrou des colis pris ici (markArrived verrouille le trajet avant ses colis).
 */
class ArrivalBatchServiceTest {

    private final AnnouncementRepository announcements = mock(AnnouncementRepository.class);
    private final BidRepository bids = mock(BidRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final TrackingActorPolicy policy = mock(TrackingActorPolicy.class);
    private final TrackingService tracking = mock(TrackingService.class);
    private final AuditService audit = mock(AuditService.class);
    private final org.springframework.context.ApplicationEventPublisher publisher =
            mock(org.springframework.context.ApplicationEventPublisher.class);
    private final TripArrivalPort port = mock(TripArrivalPort.class);
    private final ArrivalBatchService service =
            new ArrivalBatchService(new TripParcelBatch(announcements, bids, users, policy, tracking, audit,
                    mock(jakarta.persistence.EntityManager.class)), policy, tracking, port, publisher);

    private AnnouncementEntity trip;
    private UserEntity caller;
    private BidEntity inTransit;

    @BeforeEach
    void setUp() {
        trip = new AnnouncementEntity();
        ReflectionTestUtils.setField(trip, "id", UUID.randomUUID());
        caller = new UserEntity();
        ReflectionTestUtils.setField(caller, "id", UUID.randomUUID());
        inTransit = new BidEntity();
        ReflectionTestUtils.setField(inTransit, "id", UUID.randomUUID());
        inTransit.setAnnouncementId(trip.getId());
        inTransit.setStatus(BidStatus.IN_TRANSIT);
        when(users.findByFirebaseUid("uid")).thenReturn(Optional.of(caller));
        when(announcements.findById(trip.getId())).thenReturn(Optional.of(trip));
        when(bids.findByAnnouncementId(trip.getId())).thenReturn(List.of(inTransit));
        // Drapeau des magasins allumé : sinon l'endpoint n'existe pas (revue finale, point 13).
        when(policy.storesEnabled()).thenReturn(true);
    }

    @Test
    void flag_off_is_404_before_any_lock_or_read() {
        // Revue finale, point 13 : le drapeau est un vrai interrupteur, l'endpoint répond 404 drapeau éteint.
        when(policy.storesEnabled()).thenReturn(false);

        assertThatThrownBy(() -> service.arrive(trip.getId(), null, null, "uid"))
                .isInstanceOfSatisfying(YadonyBusinessException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
        verify(bids, never()).lockByAnnouncementIdAndStatusIn(any(), any());
        verify(announcements, never()).findById(any());
        verify(tracking, never()).assertOfflineTimestampNotFuture(any(), any(), any());
    }

    @Test
    void with_arrival_store_rights_are_checked_after_the_lock_then_one_store_arrival_per_parcel() {
        when(policy.usesArrivalStore(trip)).thenReturn(true);
        TrackingActorPolicy.ScanActor actor =
                new TrackingActorPolicy.ScanActor(caller.getId(), null, TrackingActorPolicy.ActorKind.CARRIER);
        when(policy.assertCanScan(eq(trip), eq(caller), eq(TrackingSide.ARRIVAL), anyString(), anyString()))
                .thenReturn(actor);
        when(tracking.receiveAtArrivalStore(eq(inTransit), eq(trip), eq(caller), eq(actor), eq(null), any()))
                .thenReturn(BatchOutcome.DONE);

        var response = service.arrive(trip.getId(), null, null, "uid");

        assertThat(response.arrived()).isEqualTo(1);
        assertThat(response.viaStore()).isTrue();
        InOrder order = inOrder(bids, policy, tracking);
        order.verify(bids).lockByAnnouncementIdAndStatusIn(trip.getId(),
                EnumSet.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT));
        order.verify(policy).assertCanScan(eq(trip), eq(caller), eq(TrackingSide.ARRIVAL), anyString(), anyString());
        order.verify(tracking).assertOfflineTimestampNotFuture(null, trip.getId(), caller.getId());
        order.verify(bids).findByAnnouncementId(trip.getId());
        order.verify(tracking).receiveAtArrivalStore(eq(inTransit), eq(trip), eq(caller), eq(actor), eq(null), any());
        verify(port, never()).markTripArrived(any(), any(), any());
        verify(audit).log(eq("ANNOUNCEMENT"), eq(trip.getId()), eq("STORE_ARRIVAL_BATCH"), eq(caller.getId()),
                anyMap());
        // un seul push d'arrivée groupé et une seule clôture du trajet pour le lot
        verify(tracking).publishBatchArrivals(eq(trip), eq(actor), any());
    }

    @Test
    void third_party_with_future_timestamp_gets_403_not_422_and_leaves_no_fraud_trace() {
        when(policy.usesArrivalStore(trip)).thenReturn(true);
        when(policy.assertCanScan(any(), any(), any(), anyString(), anyString()))
                .thenThrow(YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                        "problem.forbidden.seul-le-voyageur-de-cette-annonce-peut-scanner"));
        LocalDateTime future = LocalDateTime.now().plusHours(1);

        assertThatThrownBy(() -> service.arrive(trip.getId(), future, null, "uid"))
                .isInstanceOf(YadonyBusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", "forbidden");

        // l'heure n'est jamais contrôlée : ni 422, ni audit FRAUD_FUTURE_TIMESTAMP
        verify(tracking, never()).assertOfflineTimestampNotFuture(any(), any(), any());
        verify(tracking, never()).receiveAtArrivalStore(any(), any(), any(), any(), any(), any());
        verify(audit, never()).log(anyString(), any(), anyString(), any(), anyMap());
    }

    @Test
    void storekeeper_is_refused_before_any_write() {
        when(policy.usesArrivalStore(trip)).thenReturn(true);
        when(policy.assertCanScan(any(), any(), any(), anyString(), anyString())).thenReturn(
                new TrackingActorPolicy.ScanActor(caller.getId(), UUID.randomUUID(),
                        TrackingActorPolicy.ActorKind.STOREKEEPER));

        assertThatThrownBy(() -> service.arrive(trip.getId(), null, null, "uid"))
                .isInstanceOf(YadonyBusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", "forbidden");

        verify(tracking, never()).receiveAtArrivalStore(any(), any(), any(), any(), any(), any());
        verify(audit, never()).log(anyString(), any(), anyString(), any(), anyMap());
    }

    @Test
    void without_arrival_store_delegates_to_mark_arrived_without_locking_the_parcels() {
        when(policy.usesArrivalStore(trip)).thenReturn(false);
        when(port.markTripArrived(trip.getId(), "uid", "Marché de Cocody")).thenReturn(2);

        var response = service.arrive(trip.getId(), null, "Marché de Cocody", "uid");

        assertThat(response.arrived()).isEqualTo(2);
        assertThat(response.viaStore()).isFalse();
        verify(bids, never()).lockByAnnouncementIdAndStatusIn(any(), any());
        verify(tracking, never()).receiveAtArrivalStore(any(), any(), any(), any(), any(), any());
    }

    @Test
    void with_arrival_store_and_no_parcel_arrived_announces_the_trip_arrival_without_target() {
        // Trajet qui ne porte que des colis hors Yadony : aucun colis Yadony reçu, l'arrivée reste annoncée (sans
        // cible : ni push ni message) pour que externalparcels/ fasse arriver les siens.
        when(policy.usesArrivalStore(trip)).thenReturn(true);
        when(bids.findByAnnouncementId(trip.getId())).thenReturn(List.of());
        when(policy.assertCanScan(eq(trip), eq(caller), eq(TrackingSide.ARRIVAL), anyString(), anyString()))
                .thenReturn(new TrackingActorPolicy.ScanActor(caller.getId(), null,
                        TrackingActorPolicy.ActorKind.CREATOR));

        var response = service.arrive(trip.getId(), null, null, "uid");

        assertThat(response.arrived()).isZero();
        org.mockito.ArgumentCaptor<Object> published = org.mockito.ArgumentCaptor.forClass(Object.class);
        verify(publisher).publishEvent(published.capture());
        assertThat(published.getValue()).isInstanceOfSatisfying(
                com.yadony.api.matching.events.TripArrivedEvent.class, e -> {
                    assertThat(e.getAnnouncementId()).isEqualTo(trip.getId());
                    assertThat(e.getTargets()).isEmpty();
                });
    }

    @Test
    void with_arrival_store_and_parcels_arrived_publishes_no_second_trip_arrival() {
        when(policy.usesArrivalStore(trip)).thenReturn(true);
        TrackingActorPolicy.ScanActor actor =
                new TrackingActorPolicy.ScanActor(caller.getId(), null, TrackingActorPolicy.ActorKind.CARRIER);
        when(policy.assertCanScan(eq(trip), eq(caller), eq(TrackingSide.ARRIVAL), anyString(), anyString()))
                .thenReturn(actor);
        when(tracking.receiveAtArrivalStore(eq(inTransit), eq(trip), eq(caller), eq(actor), eq(null), any()))
                .thenAnswer(i -> {
                    List<BidEntity> arrived = i.getArgument(5);
                    arrived.add(inTransit);
                    return BatchOutcome.DONE;
                });

        service.arrive(trip.getId(), null, null, "uid");

        // L'événement du lot (avec ses cibles) part de publishBatchArrivals, une fois.
        verify(tracking).publishBatchArrivals(eq(trip), eq(actor), eq(List.of(inTransit)));
        verify(publisher, never()).publishEvent(any(Object.class));
    }

    @Test
    void refused_arrival_announces_nothing() {
        when(policy.usesArrivalStore(trip)).thenReturn(true);
        when(policy.assertCanScan(any(), any(), any(), anyString(), anyString()))
                .thenThrow(YadonyBusinessException.localized(HttpStatus.FORBIDDEN, "forbidden",
                        "problem.forbidden.seul-le-voyageur-de-cette-annonce-peut-scanner"));

        assertThatThrownBy(() -> service.arrive(trip.getId(), null, null, "uid"))
                .isInstanceOf(YadonyBusinessException.class);

        verify(publisher, never()).publishEvent(any(Object.class));
    }

    @Test
    void without_arrival_store_publishes_nothing_itself() {
        when(policy.usesArrivalStore(trip)).thenReturn(false);

        service.arrive(trip.getId(), null, null, "uid");

        // markArrived publie l'arrivée lui-même.
        verify(publisher, never()).publishEvent(any(Object.class));
    }
}
