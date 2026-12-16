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
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Images des articles de la sélection : même échéance que la capture du panier (fin du colis + N jours, ou suppression
 * douce de l'offre + N jours), un groupe par offre marqué ({@code image_purged_at}) seulement quand tous ses objets
 * sont partis, et un objet encore porté par une autre demande non purgée est gardé.
 */
@ExtendWith(MockitoExtension.class)
class ShoppingPhotoPurgeParticipantItemsTest {

    @Mock ShoppingParcelRepository parcels;
    @Mock ShoppingOrderRepository orders;
    @Mock ShoppingParcelItemRepository items;
    @Mock BidRepository bids;
    @Mock StorageService storage;
    @Mock AuditService audit;
    @Mock MessagingMediaRetentionHold hold;

    static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 14, 10, 0);
    final UUID bidId = UUID.randomUUID();
    final UUID senderId = UUID.randomUUID();
    final String robeKey = "bids/" + senderId + "/robe.jpg";
    final String pullKey = "bids/" + senderId + "/pull.jpg";
    final RecordingTransactionManager txm = new RecordingTransactionManager();
    ShoppingPhotoPurgeParticipant participant;
    ShoppingParcelEntity parcel;

    @BeforeEach
    void setUp() {
        participant = new ShoppingPhotoPurgeParticipant(parcels, orders, items, bids, storage, audit, List.of(hold),
                txm, new ShoppingProperties(true, 2, 60, 30, 10, 25, true, true));
        lenient().when(parcels.findBidIdsWithLivePhotos()).thenReturn(List.of());
        lenient().when(orders.findBidIdsWithLiveCaptures()).thenReturn(List.of());
        lenient().when(items.findBidIdsWithLiveImages()).thenReturn(List.of(bidId));
        parcel = new ShoppingParcelEntity(bidId, "Zara", LocalDate.of(2026, 12, 20));
        lenient().when(parcels.findByBidId(bidId)).thenReturn(Optional.of(parcel));
    }

    private BidEntity cancelledDaysAgo(int days) {
        BidEntity b = new BidEntity();
        b.setStatus(BidStatus.CANCELLED);
        ReflectionTestUtils.setField(b, "updatedAt", NOW.minusDays(days));
        return b;
    }

    private ShoppingParcelItemEntity item(int position, String imageKey) {
        ShoppingParcelItemEntity item = new ShoppingParcelItemEntity(bidId, position, "Robe midi satinée",
                "https://www.zara.com/fr/fr/robe-midi-p02731.html");
        item.setImageKey(imageKey);
        return item;
    }

    @Test
    void purgesItemImagesAfterRetention() {
        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(8)));
        ShoppingParcelItemEntity robe = item(0, robeKey);
        ShoppingParcelItemEntity pull = item(1, " " + pullKey + " ");
        ShoppingParcelItemEntity withoutImage = item(2, null);
        ShoppingParcelItemEntity alreadyPurged = item(3, "bids/" + senderId + "/old.jpg");
        alreadyPurged.setImagePurgedAt(NOW.minusDays(1));
        when(items.findByBidIdOrderByPositionAsc(bidId)).thenReturn(List.of(robe, pull, withoutImage, alreadyPurged));

        PhotoPurgeOutcome outcome = participant.purgeDue(7, false, 500, NOW);

        assertThat(outcome).isEqualTo(new PhotoPurgeOutcome(2, 2, 0));
        verify(storage).deleteFile(robeKey);
        verify(storage).deleteFile(pullKey);
        verify(storage, never()).deleteFile("bids/" + senderId + "/old.jpg");
        assertThat(robe.getImagePurgedAt()).isEqualTo(NOW);
        assertThat(pull.getImagePurgedAt()).isEqualTo(NOW);
        assertThat(withoutImage.getImagePurgedAt()).isNull();
        assertThat(alreadyPurged.getImagePurgedAt()).isEqualTo(NOW.minusDays(1));
        verify(items).save(robe);
        verify(items).save(pull);
        // L'audit ne porte que le nombre de fichiers : ni clé, ni nom d'article, ni lien.
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payload = ArgumentCaptor.forClass(Map.class);
        verify(audit).log(eq("BID"), eq(bidId), eq("SHOPPING_PHOTOS_PURGED"), isNull(), payload.capture());
        assertThat(payload.getValue()).containsOnlyKeys("count", "reason").containsEntry("count", 2)
                .containsEntry("reason", "RETENTION_EXPIRED");
        assertThat(payload.getValue().toString()).doesNotContain("bids/", "Robe", "zara");
        assertThat(txm.begun()).as("marquage et audit : une transaction courte").isEqualTo(1);
    }

    @Test
    void softDeletedBidPurgesItemImagesLikeCart() {
        when(bids.findById(bidId)).thenReturn(Optional.empty());
        when(parcels.isBidSoftDeletedBefore(bidId, NOW.minusDays(7))).thenReturn(true);
        String cart = "bids/" + senderId + "/cart.jpg";
        parcel.setCartCaptureKey(cart);
        parcel.setReceivedPhotoKeys("tracking/" + bidId + "/1_a.jpg");
        ShoppingParcelItemEntity robe = item(0, robeKey);
        when(items.findByBidIdOrderByPositionAsc(bidId)).thenReturn(List.of(robe));

        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(new PhotoPurgeOutcome(2, 2, 0));

        verify(storage).deleteFile(robeKey);
        verify(storage).deleteFile(cart);
        verify(storage, never()).deleteFile("tracking/" + bidId + "/1_a.jpg");
        verify(orders, never()).findByBidIdOrderByCreatedAtAsc(bidId);
        assertThat(robe.getImagePurgedAt()).isEqualTo(NOW);
        assertThat(parcel.getCartCapturePurgedAt()).isEqualTo(NOW);
        assertThat(parcel.getPhotosPurgedAt()).isNull();
    }

    @Test
    void sharedItemImageKeepsObject() {
        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(8)));
        String sharedWithCart = "bids/" + senderId + "/shared-cart.jpg";
        ShoppingParcelItemEntity robe = item(0, robeKey);
        ShoppingParcelItemEntity pull = item(1, pullKey);
        ShoppingParcelItemEntity third = item(2, sharedWithCart);
        when(items.findByBidIdOrderByPositionAsc(bidId)).thenReturn(List.of(robe, pull, third));
        // robe : encore l'image d'un article non purgé d'une autre demande ; shared-cart : sa capture du panier.
        // lenient : un stub ciblé sur une clé, les autres clés passent par l'appel normal.
        lenient().when(items.existsUnpurgedImageOnOtherBid(robeKey, bidId)).thenReturn(true);
        lenient().when(parcels.existsUnpurgedCartCaptureOnOtherBid(sharedWithCart, bidId)).thenReturn(true);

        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(new PhotoPurgeOutcome(3, 1, 0));

        verify(storage, never()).deleteFile(robeKey);
        verify(storage, never()).deleteFile(sharedWithCart);
        verify(storage).deleteFile(pullKey);
        assertThat(List.of(robe, pull, third)).allSatisfy(i -> assertThat(i.getImagePurgedAt()).isEqualTo(NOW));
    }

    @Test
    void failedDeleteLeavesItemsUnmarked() {
        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(8)));
        ShoppingParcelItemEntity robe = item(0, robeKey);
        ShoppingParcelItemEntity pull = item(1, pullKey);
        when(items.findByBidIdOrderByPositionAsc(bidId)).thenReturn(List.of(robe, pull));
        lenient().doThrow(new IllegalStateException("R2")).when(storage).deleteFile(pullKey);

        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(new PhotoPurgeOutcome(2, 1, 1));

        assertThat(robe.getImagePurgedAt()).as("groupe repris au passage suivant").isNull();
        assertThat(pull.getImagePurgedAt()).isNull();
        verify(items, never()).save(any());
        verify(audit, never()).log(anyString(), any(UUID.class), anyString(), any(), anyMap());
    }

    @Test
    void notDueOrHeld_keepsTheItemImages() {
        BidEntity running = new BidEntity();
        running.setStatus(BidStatus.PENDING);
        when(bids.findById(bidId)).thenReturn(Optional.of(running));
        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(PhotoPurgeOutcome.NONE);

        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(8)));
        when(hold.holds(eq(bidId), any())).thenReturn(true);
        assertThat(participant.purgeDue(7, false, 500, NOW)).isEqualTo(PhotoPurgeOutcome.NONE);

        verify(storage, never()).deleteFile(any());
        verify(items, never()).findByBidIdOrderByPositionAsc(any());
    }

    @Test
    void dryRun_countsItemImagesWithoutDeletingOrMarking() {
        when(bids.findById(bidId)).thenReturn(Optional.of(cancelledDaysAgo(8)));
        ShoppingParcelItemEntity robe = item(0, robeKey);
        when(items.findByBidIdOrderByPositionAsc(bidId)).thenReturn(List.of(robe));

        assertThat(participant.purgeDue(7, true, 500, NOW)).isEqualTo(new PhotoPurgeOutcome(1, 0, 0));

        verify(storage, never()).deleteFile(any());
        assertThat(robe.getImagePurgedAt()).isNull();
    }
}
