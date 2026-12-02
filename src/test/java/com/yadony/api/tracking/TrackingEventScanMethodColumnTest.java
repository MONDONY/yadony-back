package com.yadony.api.tracking;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Sous H2 ({@code ddl-auto: create}), la colonne {@code scan_method} vient de l'entité : elle doit
 * contenir la valeur la plus longue de {@link ScanMethod} ({@code DECLARATION}, 11 caractères).
 */
@DataJpaTest
@ActiveProfiles("test")
@DisplayName("TrackingEventEntity : colonne scan_method assez large pour toutes les valeurs")
class TrackingEventScanMethodColumnTest {

    @Autowired TestEntityManager em;

    @Test
    @DisplayName("chaque valeur de ScanMethod, DECLARATION comprise, s'écrit et se relit")
    void everyScanMethodRoundTrips() {
        for (ScanMethod method : ScanMethod.values()) {
            TrackingEventEntity event = new TrackingEventEntity();
            event.setBidId(UUID.randomUUID());
            event.setEventType(TrackingEventType.DEPART);
            event.setScannedAt(LocalDateTime.now(ZoneOffset.UTC));
            event.setScanMethod(method);
            UUID id = em.persistAndFlush(event).getId();
            em.clear();

            assertThat(em.find(TrackingEventEntity.class, id).getScanMethod()).isEqualTo(method);
        }
    }
}
