package com.yadony.api.shopping;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Photos de réception et captures de commande : revendiquées tant qu'elles ne sont pas purgées, sinon le rapprochement
 * R2 les effacerait. Sur H2 (profil {@code test}), schéma généré depuis les entités : prouve aussi qu'elles s'y mappent.
 */
@DataJpaTest
@ActiveProfiles("test")
@Import(ShoppingPhotoReferenceSource.class)
class ShoppingPhotoReferenceSourceTest {

    @Autowired ShoppingParcelRepository parcels;
    @Autowired ShoppingOrderRepository orders;
    @Autowired ShoppingParcelItemRepository items;
    @Autowired ShoppingPhotoReferenceSource source;

    @Test
    void receptionPhotosAndCaptures_deletedRowsIncluded_eachUnderItsPrefix() {
        UUID bid = UUID.randomUUID();
        ShoppingParcelEntity live = parcel(bid);
        live.setReceivedPhotoKeys("tracking/" + bid + "/1_a.jpg,tracking/" + bid + "/2_b.jpg");
        parcels.saveAndFlush(live);
        ShoppingParcelEntity deleted = parcel(UUID.randomUUID());
        deleted.setReceivedPhotoKeys("tracking/x/3_c.jpg");
        deleted.softDelete();
        parcels.saveAndFlush(deleted);
        ShoppingOrderEntity order = new ShoppingOrderEntity(bid, "ORD-1", new BigDecimal("10.00"), "EUR");
        order.setCaptureKey("bids/" + bid + "/capture.jpg");
        orders.saveAndFlush(order);

        assertThat(source.dedicated()).isTrue();
        assertThat(source.prefixes()).containsExactlyInAnyOrder("tracking/", "bids/");
        assertThat(source.referencedKeys("tracking/")).containsExactlyInAnyOrder(
                "tracking/" + bid + "/1_a.jpg", "tracking/" + bid + "/2_b.jpg", "tracking/x/3_c.jpg");
        assertThat(source.referencedKeys("bids/")).containsExactly("bids/" + bid + "/capture.jpg");
    }

    @Test
    void purgedFiles_areNoLongerClaimed() {
        UUID bid = UUID.randomUUID();
        ShoppingParcelEntity purged = parcel(bid);
        purged.setReceivedPhotoKeys("tracking/" + bid + "/4_d.jpg");
        purged.setPhotosPurgedAt(LocalDateTime.now());
        parcels.saveAndFlush(purged);
        ShoppingOrderEntity order = new ShoppingOrderEntity(bid, "ORD-2", new BigDecimal("10.00"), "EUR");
        order.setCaptureKey("bids/" + bid + "/old.jpg");
        order.setCapturePurgedAt(LocalDateTime.now());
        orders.saveAndFlush(order);

        assertThat(source.referencedKeys("tracking/")).doesNotContain("tracking/" + bid + "/4_d.jpg");
        assertThat(source.referencedKeys("bids/")).doesNotContain("bids/" + bid + "/old.jpg");
    }

    @Test
    void strayArrivalPhotos_areClaimedToo_untilPurged() {
        UUID bid = UUID.randomUUID();
        ShoppingParcelEntity stray = parcel(bid);
        stray.setStrayPhotoKeys("tracking/" + bid + "/5_e.jpg,tracking/" + bid + "/6_f.jpg");
        parcels.saveAndFlush(stray);
        UUID other = UUID.randomUUID();
        ShoppingParcelEntity purged = parcel(other);
        purged.setStrayPhotoKeys("tracking/" + other + "/7_g.jpg");
        purged.setStrayPhotosPurgedAt(LocalDateTime.now());
        parcels.saveAndFlush(purged);

        assertThat(source.referencedKeys("tracking/")).contains(
                "tracking/" + bid + "/5_e.jpg", "tracking/" + bid + "/6_f.jpg")
                .doesNotContain("tracking/" + other + "/7_g.jpg");
    }

    @Test
    void receptionPurge_doesNotReleaseTheStrayPhotos_andTheOtherWayRound() {
        UUID bid = UUID.randomUUID();
        ShoppingParcelEntity receptionPurged = parcel(bid);
        receptionPurged.setReceivedPhotoKeys("tracking/" + bid + "/1_a.jpg");
        receptionPurged.setStrayPhotoKeys("tracking/" + bid + "/2_b.jpg");
        receptionPurged.setPhotosPurgedAt(LocalDateTime.now());
        parcels.saveAndFlush(receptionPurged);
        UUID other = UUID.randomUUID();
        ShoppingParcelEntity strayPurged = parcel(other);
        strayPurged.setReceivedPhotoKeys("tracking/" + other + "/3_c.jpg");
        strayPurged.setStrayPhotoKeys("tracking/" + other + "/4_d.jpg");
        strayPurged.setStrayPhotosPurgedAt(LocalDateTime.now());
        parcels.saveAndFlush(strayPurged);

        assertThat(source.referencedKeys("tracking/")).contains("tracking/" + bid + "/2_b.jpg",
                "tracking/" + other + "/3_c.jpg")
                .doesNotContain("tracking/" + bid + "/1_a.jpg", "tracking/" + other + "/4_d.jpg");
    }

    @Test
    void cartCaptures_areClaimedUnderBids_deletedRowsIncluded_untilPurged() {
        UUID sender = UUID.randomUUID();
        ShoppingParcelEntity live = parcel(UUID.randomUUID());
        live.setCartCaptureKey("bids/" + sender + "/cart.jpg");
        live.setCartUrl("https://www.zara.com/fr/cart");
        parcels.saveAndFlush(live);
        ShoppingParcelEntity deleted = parcel(UUID.randomUUID());
        deleted.setCartCaptureKey("bids/" + sender + "/deleted.jpg");
        deleted.softDelete();
        parcels.saveAndFlush(deleted);
        ShoppingParcelEntity purged = parcel(UUID.randomUUID());
        purged.setCartCaptureKey("bids/" + sender + "/purged.jpg");
        purged.setCartCapturePurgedAt(LocalDateTime.now());
        parcels.saveAndFlush(purged);

        assertThat(source.referencedKeys("bids/")).contains("bids/" + sender + "/cart.jpg",
                "bids/" + sender + "/deleted.jpg").doesNotContain("bids/" + sender + "/purged.jpg");
        assertThat(source.referencedKeys("tracking/")).doesNotContain("bids/" + sender + "/cart.jpg");
    }

    @Test
    void liveCartCapture_makesTheParcelAPurgeCandidate_untilPurgedOrDeleted() {
        UUID withCapture = UUID.randomUUID();
        ShoppingParcelEntity live = parcel(withCapture);
        live.setCartCaptureKey("bids/" + UUID.randomUUID() + "/cart.jpg");
        parcels.saveAndFlush(live);
        UUID linkOnly = UUID.randomUUID();
        ShoppingParcelEntity link = parcel(linkOnly);
        link.setCartUrl("https://www.zara.com/fr/cart");
        parcels.saveAndFlush(link);
        UUID purgedBid = UUID.randomUUID();
        ShoppingParcelEntity purged = parcel(purgedBid);
        purged.setCartCaptureKey("bids/" + UUID.randomUUID() + "/old.jpg");
        purged.setCartCapturePurgedAt(LocalDateTime.now());
        parcels.saveAndFlush(purged);

        assertThat(parcels.findBidIdsWithLivePhotos()).contains(withCapture).doesNotContain(linkOnly, purgedBid);
    }

    // ── Images des articles de la sélection (lot 2b) ─────────────────────────

    @Test
    void claimsItemImagesOfDeletedRows() {
        UUID sender = UUID.randomUUID();
        UUID liveBid = UUID.randomUUID();
        ShoppingParcelItemEntity live = item(liveBid, 0);
        live.setImageKey("bids/" + sender + "/robe.jpg");
        items.saveAndFlush(live);
        items.saveAndFlush(item(liveBid, 1));
        UUID deletedBid = UUID.randomUUID();
        ShoppingParcelItemEntity deleted = item(deletedBid, 0);
        deleted.setImageKey("bids/" + sender + "/deleted.jpg");
        deleted.softDelete();
        items.saveAndFlush(deleted);

        assertThat(source.referencedKeys("bids/")).contains("bids/" + sender + "/robe.jpg",
                "bids/" + sender + "/deleted.jpg");
        assertThat(source.referencedKeys("tracking/")).doesNotContain("bids/" + sender + "/robe.jpg");
        // Candidats de la purge : les articles vivants qui portent encore une image.
        assertThat(items.findBidIdsWithLiveImages()).contains(liveBid).doesNotContain(deletedBid);
    }

    @Test
    void doesNotClaimPurgedItemImages() {
        UUID sender = UUID.randomUUID();
        UUID bid = UUID.randomUUID();
        ShoppingParcelItemEntity purged = item(bid, 0);
        purged.setImageKey("bids/" + sender + "/purged.jpg");
        purged.setImagePurgedAt(LocalDateTime.now());
        items.saveAndFlush(purged);

        assertThat(source.referencedKeys("bids/")).doesNotContain("bids/" + sender + "/purged.jpg");
        assertThat(items.findBidIdsWithLiveImages()).doesNotContain(bid);
    }

    private static ShoppingParcelItemEntity item(UUID bidId, int position) {
        return new ShoppingParcelItemEntity(bidId, position, "Robe midi satinée",
                "https://www.zara.com/fr/fr/robe-midi-p02731.html");
    }

    private static ShoppingParcelEntity parcel(UUID bidId) {
        return new ShoppingParcelEntity(bidId, "Amazon", LocalDate.now().plusDays(5));
    }
}
