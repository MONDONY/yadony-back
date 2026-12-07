package com.yadony.api.tracking;

import com.yadony.api.company.port.BidEventsAtStore.BidEventLine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Pageable;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Étapes du suivi faites à un magasin : fenêtre en UTC, lignes bornées, magasin nul : rien. */
@DisplayName("Étapes du suivi faites à un magasin")
class BidEventsAtStoreAdapterTest {

    private final TrackingEventRepository events = mock(TrackingEventRepository.class);
    private final BidEventsAtStoreAdapter adapter = new BidEventsAtStoreAdapter(events);

    @Test
    @DisplayName("la fenêtre part en UTC, les lignes reviennent avec leur instant, leur étape et leur auteur")
    void readsTheWindowAndMapsRows() {
        UUID store = UUID.randomUUID();
        UUID bid = UUID.randomUUID();
        UUID actor = UUID.randomUUID();
        TrackingEventRepository.StoreJournalRow row = new TrackingEventRepository.StoreJournalRow() {
            @Override public LocalDateTime getScannedAt() { return LocalDateTime.of(2026, 12, 7, 15, 0); }
            @Override public UUID getBidId() { return bid; }
            @Override public String getTrackingNumber() { return "DON-77B1MN3P"; }
            @Override public TrackingEventType getStep() { return TrackingEventType.STORE_ARRIVAL; }
            @Override public UUID getActorId() { return actor; }
        };
        when(events.findStoreJournal(any(), any(), any(), any())).thenReturn(List.of(row));

        List<BidEventLine> lines = adapter.eventsAtStore(store, Instant.parse("2026-12-06T23:00:00Z"),
                Instant.parse("2026-12-07T23:00:00Z"));

        assertThat(lines).containsExactly(new BidEventLine(Instant.parse("2026-12-07T15:00:00Z"), bid,
                "DON-77B1MN3P", "STORE_ARRIVAL", actor));
        ArgumentCaptor<Pageable> page = ArgumentCaptor.forClass(Pageable.class);
        verify(events).findStoreJournal(any(), any(), any(), page.capture());
        assertThat(page.getValue().getPageSize()).isEqualTo(500);
        verify(events).findStoreJournal(store, LocalDateTime.of(2026, 12, 6, 23, 0),
                LocalDateTime.of(2026, 12, 7, 23, 0), page.getValue());
    }

    @Test
    @DisplayName("magasin nul : vide, aucune lecture")
    void nullStore() {
        assertThat(adapter.eventsAtStore(null, Instant.now(), Instant.now())).isEmpty();
        verifyNoInteractions(events);
    }
}
