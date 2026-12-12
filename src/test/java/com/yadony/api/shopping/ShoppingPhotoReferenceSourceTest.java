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

    private static ShoppingParcelEntity parcel(UUID bidId) {
        return new ShoppingParcelEntity(bidId, "Amazon", LocalDate.now().plusDays(5));
    }
}
