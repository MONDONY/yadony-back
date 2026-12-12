package com.yadony.api.matching;

import com.yadony.api.common.AuditService;
import com.yadony.api.matching.events.HandoverExpiredEvent;
import com.yadony.api.matching.events.ParcelRefusedEvent;
import com.yadony.api.matching.events.TripActivityChangedEvent;
import com.yadony.api.matching.events.VoyageurNoShowEvent;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("AnnouncementCompletionListener")
class AnnouncementCompletionListenerTest {

    @Mock private BidRepository bidRepository;
    @Mock private AnnouncementRepository announcementRepository;
    @Mock private AuditService auditService;
    @Mock private ApplicationEventPublisher eventPublisher;

    private AnnouncementCompletionListener listener;

    private final UUID announcementId = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();
    private final UUID bidId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        listener = new AnnouncementCompletionListener(
                bidRepository, announcementRepository, auditService, eventPublisher);
    }

    private static void setId(Object entity, UUID id) {
        try {
            Field f = entity.getClass().getSuperclass().getDeclaredField("id");
            f.setAccessible(true);
            f.set(entity, id);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private BidEntity completedBid() {
        BidEntity bid = new BidEntity();
        setId(bid, bidId);
        bid.setAnnouncementId(announcementId);
        bid.setStatus(BidStatus.COMPLETED);
        return bid;
    }

    private BidEntity noShowBid() {
        BidEntity bid = new BidEntity();
        setId(bid, bidId);
        bid.setAnnouncementId(announcementId);
        bid.setStatus(BidStatus.NO_SHOW);
        return bid;
    }

    private BidEntity refusedBid() {
        BidEntity bid = new BidEntity();
        setId(bid, bidId);
        bid.setAnnouncementId(announcementId);
        bid.setStatus(BidStatus.PARCEL_REFUSED);
        return bid;
    }

    private AnnouncementEntity announcement(AnnouncementStatus status) {
        AnnouncementEntity a = new AnnouncementEntity();
        setId(a, announcementId);
        a.setTravelerId(travelerId);
        a.setStatus(status);
        return a;
    }

    private DeliveryConfirmedEvent deliveryEvent() {
        return new DeliveryConfirmedEvent(bidId, UUID.randomUUID(), travelerId);
    }

    private VoyageurNoShowEvent noShowEvent() {
        return new VoyageurNoShowEvent(bidId, travelerId, UUID.randomUUID(), 1);
    }

    private ParcelRefusedEvent refusedEvent() {
        return new ParcelRefusedEvent(bidId, travelerId, UUID.randomUUID(), "contenu non conforme");
    }

    // ── DeliveryConfirmedEvent ───────────────────────────────────────────────

    @Test
    @DisplayName("dernier bid livré + plus aucun ACCEPTED → annonce COMPLETED + audit")
    void lastBidCompleted_setsAnnouncementCompleted() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(completedBid()));
        AnnouncementEntity ann = announcement(AnnouncementStatus.ACTIVE);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(announcementId,
                List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED)))
                .thenReturn(false);

        listener.onDeliveryConfirmed(deliveryEvent());

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.COMPLETED);
        verify(announcementRepository).save(ann);

        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map> captor = ArgumentCaptor.forClass(Map.class);
        verify(auditService).log(
                eq("ANNOUNCEMENT"),
                eq(travelerId),
                eq("ANNOUNCEMENT_COMPLETED"),
                eq(announcementId),
                captor.capture());
        assertThat(captor.getValue()).containsEntry("previousStatus", "ACTIVE");
        assertThat(captor.getValue()).containsEntry("lastDeliveredBidId", bidId.toString());
        // FLUTTER-FC : le trajet quitte « Trajets actifs » → cache trips-summary vidé.
        verify(eventPublisher).publishEvent(new TripActivityChangedEvent(announcementId, travelerId));
        // Vie privée : le tracking efface les positions floues.
        verify(eventPublisher).publishEvent(
                new com.yadony.api.matching.events.AnnouncementCompletedEvent(announcementId));
    }

    // ── Colis hors Yadony ───────────────────────────────────────────────────

    @Test
    @DisplayName("dernier colis Yadony livré mais un colis hors Yadony encore à livrer → trajet NON complété")
    void lastBidDelivered_externalParcelStillLive_keepsTripInProgress() {
        com.yadony.api.matching.port.ExternalParcelCounts external =
                org.mockito.Mockito.mock(com.yadony.api.matching.port.ExternalParcelCounts.class);
        listener.setExternalParcelCounts(external);
        when(external.holdsTripOpen(eq(announcementId), any())).thenReturn(true);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(completedBid()));
        AnnouncementEntity ann = announcement(AnnouncementStatus.IN_PROGRESS);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(announcementId,
                List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED)))
                .thenReturn(false);

        listener.onDeliveryConfirmed(deliveryEvent());

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.IN_PROGRESS);
        verify(announcementRepository, never()).save(any());
        verify(auditService, never()).log(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("dernier colis hors Yadony clos sur un trajet parti, aucun colis en vol → trajet COMPLETED tracé")
    void lastExternalParcelClosed_onUnderwayTrip_completesTrip() {
        com.yadony.api.matching.port.ExternalParcelCounts external =
                org.mockito.Mockito.mock(com.yadony.api.matching.port.ExternalParcelCounts.class);
        listener.setExternalParcelCounts(external);
        when(external.holdsTripOpen(eq(announcementId), any())).thenReturn(false);
        AnnouncementEntity ann = announcement(AnnouncementStatus.IN_PROGRESS);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(announcementId,
                List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED)))
                .thenReturn(false);
        when(bidRepository.existsByAnnouncementIdAndStatus(announcementId, BidStatus.COMPLETED)).thenReturn(false);

        listener.onExternalParcelClosed(new com.yadony.api.externalparcels.events.ExternalParcelClosedEvent(
                announcementId, UUID.randomUUID()));

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.COMPLETED);
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map> captor = ArgumentCaptor.forClass(Map.class);
        verify(auditService).log(eq("ANNOUNCEMENT"), eq(travelerId), eq("ANNOUNCEMENT_COMPLETED"),
                eq(announcementId), captor.capture());
        assertThat(captor.getValue()).containsEntry("trigger", "LAST_EXTERNAL_PARCEL_CLOSED")
                .doesNotContainKey("lastDeliveredBidId");
        verify(eventPublisher).publishEvent(new TripActivityChangedEvent(announcementId, travelerId));
    }

    @Test
    @DisplayName("drapeau éteint en urgence avec des colis hors Yadony vivants : la fin du trajet n'en tient plus compte")
    void flagOffWithLiveExternalParcels_tripCompletes_removalRuleUntouched() {
        com.yadony.api.matching.port.ExternalParcelCounts external =
                org.mockito.Mockito.mock(com.yadony.api.matching.port.ExternalParcelCounts.class);
        listener.setExternalParcelCounts(external);
        // L'adaptateur rend faux drapeau éteint ; blocksTripRemoval (annulation, suppression) dirait toujours vrai.
        when(external.holdsTripOpen(eq(announcementId), any())).thenReturn(false);
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(completedBid()));
        AnnouncementEntity ann = announcement(AnnouncementStatus.IN_PROGRESS);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(announcementId,
                List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED)))
                .thenReturn(false);

        listener.onDeliveryConfirmed(deliveryEvent());

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.COMPLETED);
        verify(external, never()).blocksTripRemoval(any());
    }

    @Test
    @DisplayName("rattrapage : trajet parti sans plus rien en route → COMPLETED une seule fois, sous le verrou du trajet")
    void completeIfDone_completesOnce_underTheTripLock() {
        com.yadony.api.matching.port.ExternalParcelCounts external =
                org.mockito.Mockito.mock(com.yadony.api.matching.port.ExternalParcelCounts.class);
        listener.setExternalParcelCounts(external);
        AnnouncementEntity ann = announcement(AnnouncementStatus.IN_PROGRESS);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(announcementId,
                List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED)))
                .thenReturn(false);
        when(bidRepository.existsByAnnouncementIdAndStatus(announcementId, BidStatus.COMPLETED)).thenReturn(false);

        assertThat(listener.completeIfDone(announcementId)).isTrue();
        // Second contrôle (fin asynchrone concurrente) : l'état relu sous le verrou est COMPLETED, rien n'est refait.
        assertThat(listener.completeIfDone(announcementId)).isFalse();

        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map> captor = ArgumentCaptor.forClass(Map.class);
        verify(auditService, org.mockito.Mockito.times(1)).log(eq("ANNOUNCEMENT"), eq(travelerId),
                eq("ANNOUNCEMENT_COMPLETED"), eq(announcementId), captor.capture());
        assertThat(captor.getValue()).containsEntry("trigger", "COMPLETION_SWEEP");
        verify(announcementRepository, org.mockito.Mockito.times(1)).save(ann);
        verify(announcementRepository, never()).findById(any());
    }

    @Test
    @DisplayName("colis hors Yadony clos alors que d'autres restent à livrer → trajet inchangé")
    void externalParcelClosed_othersStillLive_keepsTrip() {
        com.yadony.api.matching.port.ExternalParcelCounts external =
                org.mockito.Mockito.mock(com.yadony.api.matching.port.ExternalParcelCounts.class);
        listener.setExternalParcelCounts(external);
        when(external.holdsTripOpen(eq(announcementId), any())).thenReturn(true);
        AnnouncementEntity ann = announcement(AnnouncementStatus.IN_PROGRESS);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(announcementId,
                List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED)))
                .thenReturn(false);

        listener.onExternalParcelClosed(new com.yadony.api.externalparcels.events.ExternalParcelClosedEvent(
                announcementId, UUID.randomUUID()));

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.IN_PROGRESS);
        verify(announcementRepository, never()).save(any());
    }

    @Test
    @DisplayName("colis hors Yadony annulé sur un trajet pas encore parti → trajet ouvert conservé")
    void externalParcelClosed_beforeDeparture_keepsTripOpen() {
        com.yadony.api.matching.port.ExternalParcelCounts external =
                org.mockito.Mockito.mock(com.yadony.api.matching.port.ExternalParcelCounts.class);
        listener.setExternalParcelCounts(external);
        when(external.holdsTripOpen(eq(announcementId), any())).thenReturn(false);
        AnnouncementEntity ann = announcement(AnnouncementStatus.ACTIVE);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(announcementId,
                List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED)))
                .thenReturn(false);
        when(bidRepository.existsByAnnouncementIdAndStatus(announcementId, BidStatus.COMPLETED)).thenReturn(false);

        listener.onExternalParcelClosed(new com.yadony.api.externalparcels.events.ExternalParcelClosedEvent(
                announcementId, UUID.randomUUID()));

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);
        verify(announcementRepository, never()).save(any());
    }

    @Test
    @DisplayName("régression : plus aucun ACCEPTED mais un colis encore HANDED_OVER/IN_TRANSIT → annonce NON complétée")
    void otherInTransitBidRemains_keepsStatus() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(completedBid()));
        AnnouncementEntity ann = announcement(AnnouncementStatus.IN_PROGRESS);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        // Aucun ACCEPTED ne reste, mais un colis est encore en vol (HANDED_OVER/IN_TRANSIT).
        // L'ancien code (qui ne testait que ACCEPTED) complétait le trajet à tort → Historique
        // alors qu'une livraison était en cours.
        when(bidRepository.existsByAnnouncementIdAndStatusIn(announcementId,
                List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED)))
                .thenReturn(true);

        listener.onDeliveryConfirmed(deliveryEvent());

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.IN_PROGRESS);
        verify(announcementRepository, never()).save(any());
        verify(auditService, never()).log(any(), any(), any(), any(), any());
    }

    /** Régression C2 : après un markArrived groupé, tous les colis du trajet passent
     *  ARRIVED. La première livraison confirmée complétait alors l'annonce alors que
     *  les autres colis attendaient encore leur retrait — ARRIVED doit compter comme
     *  « en vol ». Ce test vérifie que la requête d'existence interroge bien ARRIVED. */
    @Test
    @DisplayName("régression C2 : la liste « en vol » interrogée inclut ARRIVED")
    void inFlightQuery_includesArrived() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(completedBid()));
        AnnouncementEntity ann = announcement(AnnouncementStatus.IN_PROGRESS);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(eq(announcementId),
                argThat(statuses -> statuses != null && statuses.contains(BidStatus.ARRIVED))))
                .thenReturn(true);

        listener.onDeliveryConfirmed(deliveryEvent());

        // Un colis encore ARRIVED (non retiré) empêche la complétion du trajet.
        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.IN_PROGRESS);
        verify(announcementRepository, never()).save(any());
        verify(bidRepository).existsByAnnouncementIdAndStatusIn(eq(announcementId),
                argThat(statuses -> statuses.contains(BidStatus.ARRIVED)));
    }

    @Test
    @DisplayName("il reste un bid en vol (ACCEPTED/HANDED_OVER/IN_TRANSIT) → annonce inchangée")
    void otherAcceptedBidsRemain_keepsStatus() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(completedBid()));
        AnnouncementEntity ann = announcement(AnnouncementStatus.FULL);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(announcementId,
                List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED)))
                .thenReturn(true);

        listener.onDeliveryConfirmed(deliveryEvent());

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.FULL);
        verify(announcementRepository, never()).save(any());
        verify(auditService, never()).log(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("annonce déjà COMPLETED → idempotent (pas d'audit)")
    void alreadyCompleted_isIdempotent() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(completedBid()));
        AnnouncementEntity ann = announcement(AnnouncementStatus.COMPLETED);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));

        listener.onDeliveryConfirmed(deliveryEvent());

        verify(announcementRepository, never()).save(any());
        verify(auditService, never()).log(any(), any(), any(), any(), any());
        verify(bidRepository, never()).existsByAnnouncementIdAndStatusIn(any(), any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    @DisplayName("annonce CANCELLED → on ne touche pas")
    void cancelled_doesNothing() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(completedBid()));
        AnnouncementEntity ann = announcement(AnnouncementStatus.CANCELLED);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));

        listener.onDeliveryConfirmed(deliveryEvent());

        verify(announcementRepository, never()).save(any());
        verify(auditService, never()).log(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("Lot B (correction 4) : annonce REMOVED_BY_ADMIN → on ne l'écrase pas en COMPLETED")
    void removedByAdmin_doesNothing() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(completedBid()));
        AnnouncementEntity ann = announcement(AnnouncementStatus.REMOVED_BY_ADMIN);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));

        listener.onDeliveryConfirmed(deliveryEvent());

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.REMOVED_BY_ADMIN);
        verify(announcementRepository, never()).save(any());
        verify(auditService, never()).log(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("bid inconnu → log warn, no-op")
    void unknownBid_skips() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.empty());

        listener.onDeliveryConfirmed(deliveryEvent());

        verify(announcementRepository, never()).findById(any());
        verify(announcementRepository, never()).save(any());
        verify(auditService, never()).log(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("annonce inconnue → log warn, no-op")
    void unknownAnnouncement_skips() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(completedBid()));
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.empty());

        listener.onDeliveryConfirmed(deliveryEvent());

        verify(announcementRepository, never()).save(any());
        verify(auditService, never()).log(any(), any(), any(), any(), any());
    }

    // ── HandoverExpiredEvent (FLUTTER-QR) ────────────────────────────────────

    @Test
    @DisplayName("remise espèces expirée sur le dernier colis en cours → annonce COMPLETED")
    void handoverExpired_lastBid_completesAnnouncement() {
        AnnouncementEntity ann = announcement(AnnouncementStatus.IN_PROGRESS);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(announcementId,
                List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED)))
                .thenReturn(false);

        listener.onHandoverExpired(new HandoverExpiredEvent(bidId, announcementId, UUID.randomUUID(), null, true));

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.COMPLETED);
        verify(announcementRepository).save(ann);
    }

    @Test
    @DisplayName("remise espèces expirée sans trajet connu → rien")
    void handoverExpired_withoutAnnouncement_noOp() {
        listener.onHandoverExpired(new HandoverExpiredEvent(bidId, null, UUID.randomUUID(), null, true));

        verify(announcementRepository, never()).findById(any());
    }

    // ── VoyageurNoShowEvent ──────────────────────────────────────────────────

    @Test
    @DisplayName("no-show sur dernier bid ACCEPTED → annonce IN_PROGRESS → COMPLETED")
    void noShow_lastBid_completesAnnouncement() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(noShowBid()));
        AnnouncementEntity ann = announcement(AnnouncementStatus.IN_PROGRESS);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(announcementId,
                List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED)))
                .thenReturn(false);

        listener.onVoyageurNoShow(noShowEvent());

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.COMPLETED);
        verify(announcementRepository).save(ann);
    }

    @Test
    @DisplayName("no-show sur annonce ACTIVE avec bids ACCEPTED restants → annonce inchangée")
    void noShow_remainingAccepted_keepsStatus() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(noShowBid()));
        AnnouncementEntity ann = announcement(AnnouncementStatus.ACTIVE);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(announcementId,
                List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED)))
                .thenReturn(true);

        listener.onVoyageurNoShow(noShowEvent());

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);
        verify(announcementRepository, never()).save(any());
    }

    // ── ParcelRefusedEvent ───────────────────────────────────────────────────

    @Test
    @DisplayName("parcel refused sur dernier bid ACCEPTED → annonce COMPLETED")
    void parcelRefused_lastBid_completesAnnouncement() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(refusedBid()));
        AnnouncementEntity ann = announcement(AnnouncementStatus.IN_PROGRESS);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(announcementId,
                List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED)))
                .thenReturn(false);

        listener.onParcelRefused(refusedEvent());

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.COMPLETED);
        verify(announcementRepository).save(ann);
    }

    // ── YADONY-FLUTTER-PROD-15 : pas de « Terminé » sans colis livré ni départ ──

    private static final List<BidStatus> IN_FLIGHT_LIST =
            List.of(BidStatus.ACCEPTED, BidStatus.HANDED_OVER, BidStatus.IN_TRANSIT, BidStatus.ARRIVED);

    @Test
    @DisplayName("PROD-15 : refus du seul colis avant le départ → trajet ACTIVE conservé, aucun audit COMPLETED")
    void parcelRefused_onlyParcelBeforeDeparture_keepsTripOpen() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(refusedBid()));
        AnnouncementEntity ann = announcement(AnnouncementStatus.ACTIVE);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(announcementId, IN_FLIGHT_LIST)).thenReturn(false);
        when(bidRepository.existsByAnnouncementIdAndStatus(announcementId, BidStatus.COMPLETED)).thenReturn(false);

        listener.onParcelRefused(refusedEvent());

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);
        verify(announcementRepository, never()).save(any());
        verify(auditService, never()).log(any(), any(), any(), any(), any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    @DisplayName("PROD-15 : refus d'un colis alors qu'un autre est livré → trajet COMPLETED")
    void parcelRefused_otherParcelDelivered_completesTrip() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(refusedBid()));
        AnnouncementEntity ann = announcement(AnnouncementStatus.ACTIVE);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(announcementId, IN_FLIGHT_LIST)).thenReturn(false);
        when(bidRepository.existsByAnnouncementIdAndStatus(announcementId, BidStatus.COMPLETED)).thenReturn(true);

        listener.onParcelRefused(refusedEvent());

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.COMPLETED);
        verify(announcementRepository).save(ann);
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map> captor = ArgumentCaptor.forClass(Map.class);
        verify(auditService).log(eq("ANNOUNCEMENT"), eq(travelerId), eq("ANNOUNCEMENT_COMPLETED"),
                eq(announcementId), captor.capture());
        assertThat(captor.getValue()).containsEntry("trigger", "LAST_PARCEL_RESOLVED");
    }

    @Test
    @DisplayName("PROD-15 : refus du dernier colis d'un trajet parti (IN_PROGRESS), rien de livré → COMPLETED tracé")
    void parcelRefused_afterDeparture_nothingDelivered_completesWithTrigger() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(refusedBid()));
        AnnouncementEntity ann = announcement(AnnouncementStatus.IN_PROGRESS);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(announcementId, IN_FLIGHT_LIST)).thenReturn(false);
        when(bidRepository.existsByAnnouncementIdAndStatus(announcementId, BidStatus.COMPLETED)).thenReturn(false);

        listener.onParcelRefused(refusedEvent());

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.COMPLETED);
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map> captor = ArgumentCaptor.forClass(Map.class);
        verify(auditService).log(eq("ANNOUNCEMENT"), eq(travelerId), eq("ANNOUNCEMENT_COMPLETED"),
                eq(announcementId), captor.capture());
        assertThat(captor.getValue())
                .containsEntry("previousStatus", "IN_PROGRESS")
                .containsEntry("trigger", "UNDERWAY_NO_PARCEL_DELIVERED");
    }

    @Test
    @DisplayName("PROD-15 : remise espèces expirée sur le seul colis avant le départ → trajet non terminé")
    void handoverExpired_onlyParcelBeforeDeparture_keepsTripOpen() {
        AnnouncementEntity ann = announcement(AnnouncementStatus.ACTIVE);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(announcementId, IN_FLIGHT_LIST)).thenReturn(false);
        when(bidRepository.existsByAnnouncementIdAndStatus(announcementId, BidStatus.COMPLETED)).thenReturn(false);

        listener.onHandoverExpired(new HandoverExpiredEvent(bidId, announcementId, UUID.randomUUID(), travelerId, true));

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.ACTIVE);
        verify(announcementRepository, never()).save(any());
        verify(auditService, never()).log(any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("PROD-15 : no-show sur le seul colis d'un trajet FULL pas encore parti → trajet non terminé")
    void noShow_onlyParcelBeforeDeparture_keepsTripOpen() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(noShowBid()));
        AnnouncementEntity ann = announcement(AnnouncementStatus.FULL);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(announcementId, IN_FLIGHT_LIST)).thenReturn(false);
        when(bidRepository.existsByAnnouncementIdAndStatus(announcementId, BidStatus.COMPLETED)).thenReturn(false);

        listener.onVoyageurNoShow(noShowEvent());

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.FULL);
        verify(announcementRepository, never()).save(any());
    }

    @Test
    @DisplayName("livraison confirmée : le colis déclencheur compte comme livré, sans requête supplémentaire")
    void delivery_doesNotQueryDeliveredBids() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.of(completedBid()));
        AnnouncementEntity ann = announcement(AnnouncementStatus.IN_PROGRESS);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(announcementId, IN_FLIGHT_LIST)).thenReturn(false);

        listener.onDeliveryConfirmed(deliveryEvent());

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.COMPLETED);
        verify(bidRepository, never()).existsByAnnouncementIdAndStatus(any(), any());
    }

    @Test
    @DisplayName("parcel refused bid inconnu → no-op")
    void parcelRefused_unknownBid_skips() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.empty());

        listener.onParcelRefused(refusedEvent());

        verify(announcementRepository, never()).findById(any());
        verify(announcementRepository, never()).save(any());
    }

    @Test
    @DisplayName("no-show bid inconnu → log warn, no-op")
    void noShow_unknownBid_skips() {
        when(bidRepository.findById(bidId)).thenReturn(Optional.empty());

        listener.onVoyageurNoShow(noShowEvent());

        verify(announcementRepository, never()).findById(any());
        verify(announcementRepository, never()).save(any());
    }
    // ── Colis achat en ligne reporté ─────────────────────────────────────────

    @Test
    @DisplayName("seuls des colis achat en ligne reportés en vol, trajet parti → COMPLETED (ils ne retiennent plus le trajet)")
    void onlyDeferredShoppingBidsInFlight_completesTheTrip() {
        AnnouncementEntity ann = announcement(AnnouncementStatus.IN_PROGRESS);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(eq(announcementId), any())).thenReturn(true);
        when(bidRepository.onlyDeferredShoppingInFlight(eq(announcementId), any())).thenReturn(true);

        assertThat(listener.completeIfDone(announcementId)).isTrue();

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.COMPLETED);
    }

    @Test
    @DisplayName("un colis en vol qui n'est pas un achat reporté retient le trajet")
    void anotherInFlightBid_keepsTheTripOpen() {
        AnnouncementEntity ann = announcement(AnnouncementStatus.IN_PROGRESS);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(eq(announcementId), any())).thenReturn(true);
        when(bidRepository.onlyDeferredShoppingInFlight(eq(announcementId), any())).thenReturn(false);

        assertThat(listener.completeIfDone(announcementId)).isFalse();

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.IN_PROGRESS);
        verify(announcementRepository, never()).save(any());
    }

    @Test
    @DisplayName("report d'un achat au départ : le contrôle de fin du trajet est relancé, audité SHOPPING_PARCEL_DEFERRED")
    void shoppingParcelDeferred_reRunsTheCompletionCheck() {
        AnnouncementEntity ann = announcement(AnnouncementStatus.IN_PROGRESS);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(eq(announcementId), any())).thenReturn(true);
        when(bidRepository.onlyDeferredShoppingInFlight(eq(announcementId), any())).thenReturn(true);

        listener.onShoppingParcelDeferred(new com.yadony.api.shopping.events.ShoppingParcelDeferredEvent(bidId,
                UUID.randomUUID(), travelerId, announcementId));

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.COMPLETED);
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map> captor = ArgumentCaptor.forClass(Map.class);
        verify(auditService).log(eq("ANNOUNCEMENT"), eq(travelerId), eq("ANNOUNCEMENT_COMPLETED"),
                eq(announcementId), captor.capture());
        assertThat(captor.getValue()).containsEntry("trigger", "SHOPPING_PARCEL_DEFERRED");
    }

    @Test
    @DisplayName("événement de report sans trajet : ignoré")
    void shoppingParcelDeferredWithoutTrip_isIgnored() {
        listener.onShoppingParcelDeferred(new com.yadony.api.shopping.events.ShoppingParcelDeferredEvent(bidId,
                UUID.randomUUID(), travelerId, null));

        verify(announcementRepository, never()).findByIdForUpdate(any());
    }

    @Test
    @DisplayName("rattrapage du report : le contrôle de fin est relancé, audité SHOPPING_CATCH_UP")
    void shoppingCatchUpCheck_completesTripWithOnlyDeferredBids() {
        AnnouncementEntity ann = announcement(AnnouncementStatus.IN_PROGRESS);
        when(announcementRepository.findByIdForUpdate(announcementId)).thenReturn(Optional.of(ann));
        when(bidRepository.existsByAnnouncementIdAndStatusIn(eq(announcementId), any())).thenReturn(true);
        when(bidRepository.onlyDeferredShoppingInFlight(eq(announcementId), any())).thenReturn(true);

        listener.onShoppingTripCompletionCheck(
                new com.yadony.api.shopping.events.ShoppingTripCompletionCheckEvent(announcementId));

        assertThat(ann.getStatus()).isEqualTo(AnnouncementStatus.COMPLETED);
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Map> captor = ArgumentCaptor.forClass(Map.class);
        verify(auditService).log(eq("ANNOUNCEMENT"), eq(travelerId), eq("ANNOUNCEMENT_COMPLETED"),
                eq(announcementId), captor.capture());
        assertThat(captor.getValue()).containsEntry("trigger", "SHOPPING_CATCH_UP");
    }

    @Test
    @DisplayName("contrôle de fin demandé sans trajet : ignoré")
    void shoppingCatchUpCheckWithoutTrip_isIgnored() {
        listener.onShoppingTripCompletionCheck(
                new com.yadony.api.shopping.events.ShoppingTripCompletionCheckEvent(null));

        verify(announcementRepository, never()).findByIdForUpdate(any());
    }
}
