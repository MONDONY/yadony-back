package com.yadony.api.externalparcels;

import com.yadony.api.common.tracking.TrackingNumberRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Dépôts des colis hors Yadony sous H2 : chiffrement des champs, requêtes dérivées, verrou, soft delete, registre. */
@SpringBootTest
@ActiveProfiles("test")
class ExternalParcelRepositoryIntegrationTest {

    @Autowired ExternalParcelRepository parcels;
    @Autowired ExternalParcelEventRepository events;
    @Autowired List<TrackingNumberRegistry> registries;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;

    @AfterEach
    void clean() {
        jdbc.update("DELETE FROM external_parcel_events");
        jdbc.update("DELETE FROM external_parcels");
    }

    private ExternalParcelEntity save(UUID announcementId, String trackingNumber, ExternalParcelStatus status) {
        UUID token = UUID.randomUUID();
        ExternalParcelEntity p = new ExternalParcelEntity(announcementId, UUID.randomUUID(), UUID.randomUUID(), trackingNumber,
                token.toString(), token.toString().replace("-", "") + token.toString().replace("-", ""),
                "external-parcels/x.jpg", new BigDecimal("2.50"), "CLOTHING");
        p.setStatus(status);
        return parcels.saveAndFlush(p);
    }

    @Test
    void personalFields_areEncryptedAtRestAndReadBack() {
        ExternalParcelEntity p = new ExternalParcelEntity(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "DON-ENCRYPT1",
                "tok-en-clair", "h".repeat(64), "external-parcels/x.jpg", new BigDecimal("3.00"), "FOOD");
        p.setSender("Awa Diallo", "+33612345678", "k".repeat(64));
        p.setRecipient("Moussa Traoré", "+22370000000", "r".repeat(64));
        UUID id = parcels.saveAndFlush(p).getId();

        String rawName = jdbc.queryForObject("SELECT sender_name_enc FROM external_parcels WHERE id = ?",
                String.class, id);
        String rawToken = jdbc.queryForObject("SELECT public_token_enc FROM external_parcels WHERE id = ?",
                String.class, id);
        assertThat(rawName).isNotEqualTo("Awa Diallo").doesNotContain("Awa");
        assertThat(rawToken).isNotEqualTo("tok-en-clair");

        ExternalParcelEntity read = tx.execute(s -> parcels.findById(id).orElseThrow());
        assertThat(read.getSenderName()).isEqualTo("Awa Diallo");
        assertThat(read.getSenderPhone()).isEqualTo("+33612345678");
        assertThat(read.getRecipientName()).isEqualTo("Moussa Traoré");
        assertThat(read.getPublicToken()).isEqualTo("tok-en-clair");
        assertThat(read.getSenderPhoneKey()).isEqualTo("k".repeat(64));
        assertThat(read.getStatus()).isEqualTo(ExternalParcelStatus.AT_DEPARTURE_STORE);
    }

    @Test
    void derivedQueries_countAndExistByAnnouncementAndStatus() {
        UUID announcement = UUID.randomUUID();
        save(announcement, "DON-QRY00001", ExternalParcelStatus.AT_DEPARTURE_STORE);
        save(announcement, "DON-QRY00002", ExternalParcelStatus.WITH_TRAVELER);
        save(announcement, "DON-QRY00003", ExternalParcelStatus.CANCELLED);
        save(UUID.randomUUID(), "DON-QRY00004", ExternalParcelStatus.WITH_TRAVELER);

        assertThat(parcels.countByAnnouncementIdAndStatusNot(announcement, ExternalParcelStatus.CANCELLED))
                .isEqualTo(2);
        assertThat(parcels.existsByAnnouncementIdAndStatusIn(announcement,
                List.of(ExternalParcelStatus.WITH_TRAVELER, ExternalParcelStatus.ARRIVED))).isTrue();
        assertThat(parcels.existsByAnnouncementIdAndStatusIn(announcement,
                List.of(ExternalParcelStatus.DELIVERED, ExternalParcelStatus.ARRIVED))).isFalse();
    }

    @Test
    void lookups_byTokenHashTrackingNumberAndIdForUpdate() {
        ExternalParcelEntity p = save(UUID.randomUUID(), "DON-LOOKUP01", ExternalParcelStatus.ARRIVED);

        assertThat(parcels.findByPublicTokenHash(p.getPublicTokenHash())).get()
                .extracting(ExternalParcelEntity::getId).isEqualTo(p.getId());
        assertThat(parcels.findByTrackingNumber("DON-LOOKUP01")).isPresent();
        assertThat(parcels.findByTrackingNumber("DON-NOPE0000")).isEmpty();
        Optional<ExternalParcelEntity> locked = tx.execute(s -> parcels.findByIdForUpdate(p.getId()));
        Optional<ExternalParcelEntity> missing = tx.execute(s -> parcels.findByIdForUpdate(UUID.randomUUID()));
        assertThat(locked).isPresent();
        assertThat(missing).isEmpty();
    }

    @Test
    void softDeletedParcel_isInvisibleAndItsNumberIsFreeForTheRegistry() {
        ExternalParcelEntity p = save(UUID.randomUUID(), "DON-SOFTDEL1", ExternalParcelStatus.CANCELLED);
        ExternalParcelTrackingNumberRegistry registry = registries.stream()
                .filter(ExternalParcelTrackingNumberRegistry.class::isInstance)
                .map(ExternalParcelTrackingNumberRegistry.class::cast).findFirst().orElseThrow();
        assertThat(registry.isTaken("DON-SOFTDEL1")).isTrue();

        tx.executeWithoutResult(s -> parcels.findById(p.getId()).orElseThrow().softDelete());

        assertThat(parcels.findById(p.getId())).isEmpty();
        assertThat(registry.isTaken("DON-SOFTDEL1")).isFalse();
    }

    @Test
    void questionsDueForTripCreator_readOnlyThatAccountsParcels_oldestFirst_andBounded() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 6, 12, 0);
        UUID me = UUID.randomUUID();
        UUID myTrip = UUID.randomUUID();
        // Arriéré d'un autre compte, plus ancien que tout : jamais lu pour moi.
        for (int i = 0; i < 30; i++) {
            saveArrived(UUID.randomUUID(), UUID.randomUUID(), String.format("DON-OTH%05d", i),
                    now.minusDays(400 + i), false);
        }
        ExternalParcelEntity recent = saveArrived(myTrip, me, "DON-ME000001", now.minusHours(1), false);
        ExternalParcelEntity oldest = saveArrived(myTrip, me, "DON-ME000002", now.minusHours(30), false);
        saveArrived(myTrip, me, "DON-ME000003", now.plusHours(2), false);
        saveArrived(myTrip, me, "DON-ME000004", now.minusHours(50), true);

        assertThat(parcels.findQuestionsDueForTripCreator(me, now, PageRequest.of(0, 10)))
                .extracting(ExternalParcelEntity::getId).containsExactly(oldest.getId(), recent.getId());
        assertThat(parcels.findQuestionsDueForTripCreator(me, now, PageRequest.of(0, 1)))
                .extracting(ExternalParcelEntity::getId).containsExactly(oldest.getId());
    }

    private ExternalParcelEntity saveArrived(UUID announcementId, UUID tripCreatorId, String trackingNumber,
                                             LocalDateTime dueAt, boolean anonymized) {
        UUID token = UUID.randomUUID();
        ExternalParcelEntity p = new ExternalParcelEntity(announcementId, tripCreatorId, tripCreatorId, trackingNumber,
                token.toString(), token.toString().replace("-", "") + token.toString().replace("-", ""),
                "external-parcels/x.jpg", new BigDecimal("2.50"), "CLOTHING");
        p.setStatus(ExternalParcelStatus.ARRIVED);
        p.setDeliveryQuestionDueAt(dueAt);
        if (anonymized) {
            p.setAnonymizedAt(dueAt);
        }
        return parcels.saveAndFlush(p);
    }

    @Test
    void events_areListedInChronologicalOrder() {
        ExternalParcelEntity p = save(UUID.randomUUID(), "DON-EVENT001", ExternalParcelStatus.WITH_TRAVELER);
        LocalDateTime t0 = LocalDateTime.of(2026, 12, 1, 10, 0);
        events.saveAndFlush(new ExternalParcelEventEntity(p.getId(), ExternalParcelEventType.HANDED_TO_TRAVELER,
                UUID.randomUUID(), null, t0.plusHours(2)));
        events.saveAndFlush(new ExternalParcelEventEntity(p.getId(), ExternalParcelEventType.CREATED,
                UUID.randomUUID(), UUID.randomUUID(), t0));

        assertThat(events.findByExternalParcelIdOrderByOccurredAtAsc(p.getId()))
                .extracting(ExternalParcelEventEntity::getType)
                .containsExactly(ExternalParcelEventType.CREATED, ExternalParcelEventType.HANDED_TO_TRAVELER);
    }
}
