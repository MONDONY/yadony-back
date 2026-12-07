package com.yadony.api.externalparcels;

import com.yadony.api.common.media.MediaKeyReferenceSource;
import com.yadony.api.common.media.PhotoReconciliationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Photos des colis hors Yadony dans le rapprochement R2 ↔ base : le préfixe {@code external_parcels/} est rapproché
 * (une photo envoyée pour un colis jamais créé finit supprimée après 24 h, comme les autres préfixes), et toute photo
 * encore portée par un colis, même supprimé logiquement, est revendiquée. Un colis anonymisé ne porte plus de clé : sa
 * photo a été supprimée par la rétention, rien n'est à garder.
 */
@SpringBootTest
@ActiveProfiles("test")
class ExternalParcelPhotoReferenceSourceTest {

    private static final String PREFIX = "external_parcels/";

    @Autowired ExternalParcelPhotoReferenceSource source;
    @Autowired ExternalParcelRepository parcels;
    @Autowired JdbcTemplate jdbc;

    @AfterEach
    void clean() {
        jdbc.update("DELETE FROM external_parcel_events");
        jdbc.update("DELETE FROM external_parcels");
    }

    private ExternalParcelEntity save(String trackingNumber, String photoKey) {
        UUID token = UUID.randomUUID();
        ExternalParcelEntity p = new ExternalParcelEntity(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                trackingNumber, token.toString(), token.toString().replace("-", "") + token.toString().replace("-", ""),
                photoKey, new BigDecimal("2.50"), "CLOTHING");
        p.setStatus(ExternalParcelStatus.WITH_TRAVELER);
        return parcels.saveAndFlush(p);
    }

    @Test
    void externalParcelsPrefix_isReconciled_withThisDedicatedSource() {
        assertThat(PhotoReconciliationService.RECONCILED_PREFIXES).contains(PREFIX);
        assertThat(source.dedicated()).isTrue();
        assertThat(source.prefixes()).containsExactly(PREFIX);
        assertThat(source).isInstanceOf(MediaKeyReferenceSource.class);
    }

    @Test
    void referencedKeys_liveAndSoftDeletedParcels_areClaimed_anonymizedHaveNoKey() {
        UUID trip = UUID.randomUUID();
        save("DON-PHOTO001", PREFIX + trip + "/1_live.jpg");
        ExternalParcelEntity deleted = save("DON-PHOTO002", PREFIX + trip + "/2_deleted.jpg");
        jdbc.update("UPDATE external_parcels SET deleted_at = CURRENT_TIMESTAMP WHERE id = ?", deleted.getId());
        ExternalParcelEntity anonymized = save("DON-PHOTO003", PREFIX + trip + "/3_anonymized.jpg");
        jdbc.update("UPDATE external_parcels SET photo_key = NULL, anonymized_at = ? WHERE id = ?",
                LocalDateTime.of(2027, 12, 1, 0, 0), anonymized.getId());

        assertThat(source.referencedKeys(PREFIX)).containsExactlyInAnyOrder(
                PREFIX + trip + "/1_live.jpg", PREFIX + trip + "/2_deleted.jpg");
        assertThat(source.referencedKeys("tracking/")).isEmpty();
    }
}
