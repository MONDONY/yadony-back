package com.yadony.api.shopping;

import com.yadony.api.common.AuditService;
import com.yadony.api.common.MessagingMediaRetentionHold;
import com.yadony.api.common.StorageService;
import com.yadony.api.common.media.PhotoPurgeOutcome;
import com.yadony.api.common.media.RecordingTransactionManager;
import com.yadony.api.matching.BidEntity;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.BidStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Photos des colis achat en ligne (réception, carton orphelin) et captures de commande : purgées N jours après la fin
 * du colis, avec les règles et retenues des photos de suivi ; chaque groupe de fichiers a son marqueur.
 */
@ExtendWith(MockitoExtension.class)
class ShoppingPhotoPurgeParticipantTest {

    @Mock ShoppingParcelRepository parcels;
    @Mock ShoppingOrderRepository orders;
    @Mock ShoppingParcelItemRepository items;
    @Mock BidRepository bids;
    @Mock StorageService storage;
    @Mock AuditService audit;
    @Mock MessagingMediaRetentionHold hold;

    static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 12, 10, 0);
    final UUID bidId = UUID.randomUUID();
    final String reception1 = "tracking/" + bidId + "/1_a.jpg";
    final String reception2 = "tracking/" + bidId + "/2_b.jpg";
    final String stray = "tracking/" + bidId + "/3_c.jpg";
    final String capture = "bids/" + UUID.randomUUID() + "/capture.jpg";
    final RecordingTransactionManager txm = new RecordingTransactionManager();
    ShoppingPhotoPurgeParticipant participant;

    @BeforeEach
    void setUp() {
        participant = new ShoppingPhotoPurgeParticipant(parcels, orders, items, bids, storage, audit, List.of(hold), txm,
                new ShoppingProperties(true, 2, 60, 30, 10, 25, true, true));
        lenient().when(parcels.findBidIdsWithLivePhotos()).thenReturn(List.of(bidId));
        lenient().when(orders.findBidIdsWithLiveCaptures()).thenReturn(List.of());
    }

    private BidEntity cancelledDaysAgo(int days) {
        BidEntity b = new BidEntity();
        b.setStatus(BidStatus.CANCELLED);
        ReflectionTestUtils.setField(b, "updatedAt", NOW.minusDays(days));
        return b;
    }

    private ShoppingParcelEntity parcel(String receivedKeys, String strayKeys) {
        ShoppingParcelEntity p = new ShoppingParcelEntity(bidId, "Zara", LocalDate.of(2026, 12, 20));
        p.setReceivedPhotoKeys(receivedKeys);
        p.setStrayPhotoKeys(strayKeys);
        when(parcels.findByBidId(bidId)).thenReturn(Optional.of(p));
        return p;
    }

    private ShoppingOrderEntity order(String key) {
        ShoppingOrderEntity o = new ShoppingOrderEntity(bidId, "ORD-1", new BigDecimal("10.00"), "EUR");
        o.setCaptureKey(key);
        return o;
    }

    @Test
    void name_isShopping() {
        assertThat(participant.name()).isEqualTo("shopping");
    }

    @Test
    void dueBid_deletesEveryFileAndMarksEachGroup_oneAuditWithoutPersonalData() {
        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(8)));
        ShoppingParcelEntity p = parcel(reception1 + "," + reception2, stray);
        ShoppingOrderEntity o = order(capture);
        when(orders.findByBidIdOrderByCreatedAtAsc(bidId)).thenReturn(List.of(o));

        PhotoPurgeOutcome outcome = participant.purgeDue(7, false, 500, NOW);

        assertThat(outcome).isEqualTo(new PhotoPurgeOutcome(4, 4, 0));
        for (String key : List.of(reception1, reception2, stray, capture)) {
            verify(storage).deleteFile(key);
        }
        assertThat(p.getPhotosPurgedAt()).isEqualTo(NOW);
        assertThat(p.getStrayPhotosPurgedAt()).isEqualTo(NOW);
        assertThat(o.getCapturePurgedAt()).isEqualTo(NOW);
        verify(parcels).save(p);
        verify(orders).save(o);
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(audit).log(eq("BID"), eq(bidId), eq("SHOPPING_PHOTOS_PURGED"), isNull(), payload.capture());
        assertThat(payload.getValue()).containsOnlyKeys("count", "reason")
                .containsEntry("count", 4).containsEntry("reason", "RETENTION_EXPIRED");
    }

    @Test
    void cartCapture_isPurgedWithTheParcel_andMarkedOnItsOwn() {
        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(8)));
        ShoppingParcelEntity p = parcel(null, null);
        String cart = "bids/" + UUID.randomUUID() + "/cart.jpg";
        p.setCartCaptureKey(" " + cart + " ");
        when(orders.findByBidIdOrderByCreatedAtAsc(bidId)).thenReturn(List.of());

        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(new PhotoPurgeOutcome(1, 1, 0));

        verify(storage).deleteFile(cart);
        assertThat(p.getCartCapturePurgedAt()).isEqualTo(NOW);
        assertThat(p.getPhotosPurgedAt()).as("aucune photo de réception : marqueur intact").isNull();
        verify(parcels).save(p);
    }

    @Test
    void cartCapture_alreadyPurgedOrAbsent_isNotTouched_andAFailureLeavesItUnmarked() {
        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(8)));
        ShoppingParcelEntity p = parcel(reception1, null);
        p.setCartCaptureKey("bids/x/old.jpg");
        p.setCartCapturePurgedAt(NOW.minusDays(2));
        when(orders.findByBidIdOrderByCreatedAtAsc(bidId)).thenReturn(List.of());

        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(new PhotoPurgeOutcome(1, 1, 0));
        verify(storage, never()).deleteFile("bids/x/old.jpg");

        p.setCartCapturePurgedAt(null);
        p.setPhotosPurgedAt(NOW);
        lenient().doThrow(new IllegalStateException("R2")).when(storage).deleteFile("bids/x/old.jpg");
        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(new PhotoPurgeOutcome(1, 0, 1));
        assertThat(p.getCartCapturePurgedAt()).isNull();
    }

    // ── Offre supprimée en douceur (paiement abandonné, reprise) ────────────

    @Test
    void softDeletedOffer_cartCaptureIsPurgedNDaysAfterTheDeletion_otherFilesStayClosedByDefault() {
        when(bids.findById(bidId)).thenReturn(Optional.empty());
        when(parcels.isBidSoftDeletedBefore(bidId, NOW.minusDays(7))).thenReturn(true);
        ShoppingParcelEntity p = parcel(reception1, null);
        String cart = "bids/" + UUID.randomUUID() + "/cart.jpg";
        p.setCartCaptureKey(cart);

        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(new PhotoPurgeOutcome(1, 1, 0));

        verify(storage).deleteFile(cart);
        verify(storage, never()).deleteFile(reception1);
        verify(orders, never()).findByBidIdOrderByCreatedAtAsc(bidId);
        assertThat(p.getCartCapturePurgedAt()).isEqualTo(NOW);
        assertThat(p.getPhotosPurgedAt()).isNull();
        verify(audit).log(eq("BID"), eq(bidId), eq("SHOPPING_PHOTOS_PURGED"), isNull(), anyMap());
    }

    @Test
    void softDeletedOffer_beforeTheDelayMissingOrHeld_keepsTheCapture() {
        when(bids.findById(bidId)).thenReturn(Optional.empty());

        // Supprimée depuis moins de N jours, ou absente : la base répond faux.
        when(parcels.isBidSoftDeletedBefore(bidId, NOW.minusDays(7))).thenReturn(false);
        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(PhotoPurgeOutcome.NONE);

        when(parcels.isBidSoftDeletedBefore(bidId, NOW.minusDays(7))).thenReturn(true);
        when(hold.holds(eq(bidId), any())).thenReturn(true);
        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(PhotoPurgeOutcome.NONE);

        verify(storage, never()).deleteFile(any());
        verify(parcels, never()).findByBidId(bidId);
    }

    @Test
    void cartCaptureStillCarriedByAnotherRequest_isMarkedWithoutDeletingTheObject() {
        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(8)));
        ShoppingParcelEntity p = parcel(null, null);
        String cart = "bids/" + UUID.randomUUID() + "/cart.jpg";
        p.setCartCaptureKey(cart);
        when(orders.findByBidIdOrderByCreatedAtAsc(bidId)).thenReturn(List.of());
        when(parcels.existsUnpurgedCartCaptureOnOtherBid(cart, bidId)).thenReturn(true);

        // Rien de supprimé dans R2 (l'autre demande l'affiche encore), rien en échec : la fiche est seulement marquée.
        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(new PhotoPurgeOutcome(1, 0, 0));

        verify(storage, never()).deleteFile(cart);
        assertThat(p.getCartCapturePurgedAt()).isEqualTo(NOW);
    }

    @Test
    void receptionPurge_leavesTheStrayFilesAlone_andTheOtherWayRound() {
        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(8)));
        ShoppingParcelEntity p = parcel(reception1, stray);
        p.setPhotosPurgedAt(NOW.minusDays(1));
        when(orders.findByBidIdOrderByCreatedAtAsc(bidId)).thenReturn(List.of());

        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(new PhotoPurgeOutcome(1, 1, 0));

        verify(storage, never()).deleteFile(reception1);
        verify(storage).deleteFile(stray);
        assertThat(p.getPhotosPurgedAt()).isEqualTo(NOW.minusDays(1));
        assertThat(p.getStrayPhotosPurgedAt()).isEqualTo(NOW);
    }

    @Test
    void missingObject_countsAsDeleted() {
        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(8)));
        ShoppingParcelEntity p = parcel(reception1, null);
        when(orders.findByBidIdOrderByCreatedAtAsc(bidId)).thenReturn(List.of());
        doThrow(NoSuchKeyException.builder().build()).when(storage).deleteFile(any());

        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(new PhotoPurgeOutcome(1, 1, 0));
        assertThat(p.getPhotosPurgedAt()).isEqualTo(NOW);
    }

    @Test
    void oneFailedFile_keepsItsGroupUnmarked_butTheOtherGroupsAreMarked() {
        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(8)));
        ShoppingParcelEntity p = parcel(reception1 + "," + reception2, null);
        ShoppingOrderEntity o = order(capture);
        when(orders.findByBidIdOrderByCreatedAtAsc(bidId)).thenReturn(List.of(o));
        // lenient : un stub ciblé sur une clé, les autres clés passent par l'appel normal
        lenient().doThrow(new IllegalStateException("R2")).when(storage).deleteFile(reception2);

        PhotoPurgeOutcome outcome = participant.purgeDue(7, false, 500, NOW);

        assertThat(outcome).isEqualTo(new PhotoPurgeOutcome(3, 2, 1));
        assertThat(p.getPhotosPurgedAt()).as("le groupe est repris au passage suivant").isNull();
        assertThat(o.getCapturePurgedAt()).isEqualTo(NOW);
        verify(storage).deleteFile(reception1);
    }

    @Test
    void everyFileFailing_marksNothing_noAudit() {
        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(8)));
        ShoppingParcelEntity p = parcel(reception1, null);
        when(orders.findByBidIdOrderByCreatedAtAsc(bidId)).thenReturn(List.of());
        doThrow(new IllegalStateException("R2")).when(storage).deleteFile(any());

        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(new PhotoPurgeOutcome(1, 0, 1));

        assertThat(p.getPhotosPurgedAt()).isNull();
        verify(parcels, never()).save(any());
        verify(audit, never()).log(anyString(), any(UUID.class), anyString(), any(), anyMap());
    }

    @Test
    void notDue_keepsEverything_runningRecentHeldOrMissingBid() {
        BidEntity running = new BidEntity();
        running.setStatus(BidStatus.ACCEPTED);
        when(bids.findById(bidId)).thenReturn(Optional.of(running));
        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(PhotoPurgeOutcome.NONE);

        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(3)));
        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(PhotoPurgeOutcome.NONE);

        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(8)));
        when(hold.holds(eq(bidId), any())).thenReturn(true);
        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(PhotoPurgeOutcome.NONE);

        when(bids.findById(bidId)).thenReturn(Optional.empty());
        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(PhotoPurgeOutcome.NONE);

        verify(storage, never()).deleteFile(any());
    }

    @Test
    void dryRun_countsWithoutDeletingOrMarking() {
        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(8)));
        ShoppingParcelEntity p = parcel(reception1, stray);
        ShoppingOrderEntity o = order(capture);
        when(orders.findByBidIdOrderByCreatedAtAsc(bidId)).thenReturn(List.of(o));

        assertThat(participant.purgeDue(7, true, 500, NOW)).isEqualTo(new PhotoPurgeOutcome(3, 0, 0));

        verify(storage, never()).deleteFile(any());
        assertThat(p.getPhotosPurgedAt()).isNull();
        assertThat(p.getStrayPhotosPurgedAt()).isNull();
        assertThat(o.getCapturePurgedAt()).isNull();
        verify(audit, never()).log(anyString(), any(UUID.class), anyString(), any(), anyMap());
    }

    @Test
    void orderWithoutCaptureOrAlreadyPurged_isIgnored_andBlankKeyListsToo() {
        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(8)));
        parcel(" ", "");
        ShoppingOrderEntity noCapture = order(null);
        ShoppingOrderEntity purged = order(capture);
        purged.setCapturePurgedAt(NOW.minusDays(2));
        when(orders.findByBidIdOrderByCreatedAtAsc(bidId)).thenReturn(List.of(noCapture, purged));

        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(PhotoPurgeOutcome.NONE);

        verify(storage, never()).deleteFile(any());
    }

    @Test
    void bidOfOnlyCaptures_isPurgedWithoutAParcelRow() {
        lenient().when(parcels.findBidIdsWithLivePhotos()).thenReturn(List.of());
        when(orders.findBidIdsWithLiveCaptures()).thenReturn(List.of(bidId));
        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(8)));
        when(parcels.findByBidId(bidId)).thenReturn(Optional.empty());
        ShoppingOrderEntity o = order(capture);
        when(orders.findByBidIdOrderByCreatedAtAsc(bidId)).thenReturn(List.of(o));

        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(new PhotoPurgeOutcome(1, 1, 0));
        assertThat(o.getCapturePurgedAt()).isEqualTo(NOW);
    }

    @Test
    void limitStopsTheScanAfterTheBidThatReachedIt() {
        UUID other = UUID.randomUUID();
        when(parcels.findBidIdsWithLivePhotos()).thenReturn(List.of(bidId, other));
        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(8)));
        parcel(reception1, null);
        when(orders.findByBidIdOrderByCreatedAtAsc(bidId)).thenReturn(List.of());

        assertThat(participant.purgeDue(7, false, 1, NOW)).isEqualTo(new PhotoPurgeOutcome(1, 1, 0));

        verify(bids, never()).findById(other);
    }

    @Test
    void sameBidInBothLists_isHandledOnce() {
        when(orders.findBidIdsWithLiveCaptures()).thenReturn(List.of(bidId));
        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(8)));
        parcel(reception1, null);
        when(orders.findByBidIdOrderByCreatedAtAsc(bidId)).thenReturn(List.of());

        participant.purgeDue(7, false, 500, NOW);

        verify(bids).findById(bidId);
    }

    @Test
    void noR2CallIsMadeInsideATransaction() {
        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(8)));
        parcel(reception1, null);
        when(orders.findByBidIdOrderByCreatedAtAsc(bidId)).thenReturn(List.of());
        doAnswer(call -> {
            assertThat(RecordingTransactionManager.active()).as("R2 hors transaction").isFalse();
            return null;
        }).when(storage).deleteFile(any());

        participant.purgeDue(7, false, 500, NOW);

        assertThat(txm.begun()).as("marquage et audit : une transaction courte").isEqualTo(1);
    }

    // ── Carton orphelin : le délai de retrait passe avant la purge ───────────

    @Test
    void strayPhotos_declaredYesterdayOnABidCancelledLongAgo_areKeptUntilThePickupWindowEnds() {
        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(30)));
        ShoppingParcelEntity p = parcel(null, stray);
        p.setStrayArrivalAt(NOW.minusDays(1));
        lenient().when(orders.findByBidIdOrderByCreatedAtAsc(bidId)).thenReturn(List.of());

        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(PhotoPurgeOutcome.NONE);

        verify(storage, never()).deleteFile(any());
        assertThat(p.getStrayPhotosPurgedAt()).as("ni supprimé ni marqué").isNull();
        verify(parcels, never()).save(any());
    }

    @Test
    void strayPhotos_declaredThirtyOneDaysAgo_arePurged() {
        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(30)));
        ShoppingParcelEntity p = parcel(null, stray);
        p.setStrayArrivalAt(NOW.minusDays(31));
        when(orders.findByBidIdOrderByCreatedAtAsc(bidId)).thenReturn(List.of());

        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(new PhotoPurgeOutcome(1, 1, 0));

        verify(storage).deleteFile(stray);
        assertThat(p.getStrayPhotosPurgedAt()).isEqualTo(NOW);
    }

    @Test
    void strayWindow_isTheLongerOfRetentionAndPickupDays_andTheReceptionGroupWaitsToo() {
        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(50)));
        ShoppingParcelEntity p = parcel(reception1, stray);
        p.setStrayArrivalAt(NOW.minusDays(35));
        lenient().when(orders.findByBidIdOrderByCreatedAtAsc(bidId)).thenReturn(List.of());

        // Rétention de 40 jours, plus longue que le délai de retrait (30) : déclaré il y a 35 jours, tout reste.
        assertThat(participant.purgeDue(40, false, 500, NOW)).isEqualTo(PhotoPurgeOutcome.NONE);
        verify(storage, never()).deleteFile(any());

        p.setStrayArrivalAt(NOW.minusDays(41));
        assertThat(participant.purgeDue(40, false, 500, NOW)).isEqualTo(new PhotoPurgeOutcome(2, 2, 0));
        verify(storage).deleteFile(reception1);
        verify(storage).deleteFile(stray);
    }

    /**
     * Carton signalé automatiquement (achat reçu puis colis annulé ou refusé) : le voyageur ne peut plus déclarer, il n'y
     * a pas de photo de carton. Les photos de réception sont alors les seules preuves de l'objet : elles attendent la fin
     * du délai de retrait, pas la fin de l'offre plus la rétention.
     */
    @Test
    void receptionPhotos_ofAnAutoFlaggedCarton_areKeptUntilThePickupWindowEnds() {
        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(8)));
        ShoppingParcelEntity p = parcel(reception1 + "," + reception2, null);
        p.setStrayArrivalAt(NOW.minusDays(8));
        lenient().when(orders.findByBidIdOrderByCreatedAtAsc(bidId)).thenReturn(List.of());

        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(PhotoPurgeOutcome.NONE);
        verify(storage, never()).deleteFile(any());
        assertThat(p.getPhotosPurgedAt()).isNull();

        p.setStrayArrivalAt(NOW.minusDays(31));
        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(new PhotoPurgeOutcome(2, 2, 0));
        assertThat(p.getPhotosPurgedAt()).isEqualTo(NOW);
    }
}
