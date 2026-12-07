package com.yadony.api.externalparcels;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Borne de 500 colis par côté : alerte sans donnée personnelle, numéro exact filtré avant la coupe. */
@DisplayName("Borne de lecture des colis hors Yadony d'un magasin")
class ExternalParcelsAtStoreAdapterLimitTest {

    private final ExternalParcelRepository parcels = mock(ExternalParcelRepository.class);
    private final ExternalParcelEventRepository events = mock(ExternalParcelEventRepository.class);
    private final ExternalParcelsAtStoreAdapter adapter = new ExternalParcelsAtStoreAdapter(parcels, events,
            new ExternalParcelsProperties(true, 50, Duration.ofHours(24), Duration.ofDays(365), "https://yadony.com",
                    "https://yadony.com/app", "0 0/15 * * * *", Duration.ofDays(90), Duration.ofDays(30),
                    Duration.ofDays(30), Duration.ofDays(30)));
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(ExternalParcelsAtStoreAdapter.class);
    private final UUID storeId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        logs.start();
        logger.addAppender(logs);
        when(parcels.findAllById(any())).thenReturn(List.of());
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logs);
    }

    private static List<ExternalParcelRepository.StoreRow> rows(int n) {
        List<ExternalParcelRepository.StoreRow> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            UUID id = UUID.randomUUID();
            out.add(new ExternalParcelRepository.StoreRow() {
                @Override public UUID getId() { return id; }
                @Override public UUID getAnnouncementId() { return UUID.randomUUID(); }
                @Override public java.time.LocalDate getDepartureDate() { return null; }
                @Override public String getDepartureCity() { return "Paris"; }
                @Override public String getArrivalCity() { return "Abidjan"; }
                @Override public UUID getCompanyId() { return UUID.randomUUID(); }
                @Override public UUID getDepartureStoreId() { return null; }
                @Override public UUID getArrivalStoreId() { return null; }
            });
        }
        return out;
    }

    @Test
    @DisplayName("500 colis lus : une alerte avec le magasin et le côté, sans nom ni numéro ni téléphone")
    void warnsWhenTheBoundIsReached() {
        when(parcels.findAtArrivalStore(eq(storeId), eq(ExternalParcelStatus.ARRIVED), any(), any()))
                .thenReturn(rows(500));

        adapter.toDeliver(storeId, "awa");

        assertThat(logs.list).singleElement().satisfies(e -> {
            assertThat(e.getLevel()).isEqualTo(Level.WARN);
            assertThat(e.getFormattedMessage()).contains(storeId.toString()).contains("ARRIVAL").contains("500")
                    .doesNotContain("awa");
        });
    }

    @Test
    @DisplayName("moins de 500 colis lus : aucune alerte ; chaque côté de « à recevoir » est borné à part")
    void noWarningBelowTheBound() {
        when(parcels.findAtArrivalStore(eq(storeId), eq(ExternalParcelStatus.WITH_TRAVELER), any(), any()))
                .thenReturn(rows(499));
        when(parcels.findAtDepartureStore(eq(storeId), eq(ExternalParcelStatus.AT_DEPARTURE_STORE), any(), any()))
                .thenReturn(rows(500));

        adapter.toReceive(storeId, null);

        assertThat(logs.list).singleElement()
                .satisfies(e -> assertThat(e.getFormattedMessage()).contains("DEPARTURE"));
    }

    @Test
    @DisplayName("un numéro complet part en SQL (forme enregistrée), une saisie qui n'en est pas un part vide")
    void exactNumberGoesToSql() {
        when(parcels.findAtArrivalStore(any(), any(), any(), any())).thenReturn(List.of());

        adapter.toDeliver(storeId, " don 77b1mn3p\r\n");
        adapter.toDeliver(storeId, "awa");
        adapter.toDeliver(storeId, null);

        verify(parcels).findAtArrivalStore(eq(storeId), eq(ExternalParcelStatus.ARRIVED), eq("DON-77B1MN3P"), any());
        verify(parcels, org.mockito.Mockito.times(2)).findAtArrivalStore(eq(storeId),
                eq(ExternalParcelStatus.ARRIVED), eq(""), any());
    }
}
