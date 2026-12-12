package com.yadony.api.shopping;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.yadony.api.matching.BidRepository;
import com.yadony.api.matching.events.AnnouncementInProgressEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Report au départ et rattrapage : un échec est journalisé avec l'identifiant (colis ou trajet) et le type d'erreur
 * seuls. Une violation de contrainte de PostgreSQL cite la ligne entière (« Failing row contains (…) », rue et nom
 * compris) : ni son message ni sa trace ne doivent atteindre les journaux. Les colis suivants sont traités.
 */
class ShoppingFailureLogsTest {

    private static final String SENSITIVE = "Failing row contains (12 rue des Lilas, Fatou Sylla)";

    private final BidRepository bids = mock(BidRepository.class);
    private final ShoppingParcelRepository parcels = mock(ShoppingParcelRepository.class);
    private final ShoppingDeferralService deferral = mock(ShoppingDeferralService.class);
    private final UUID first = UUID.randomUUID();
    private final UUID second = UUID.randomUUID();
    private final UUID tripId = UUID.randomUUID();

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private Logger attached;

    private void capture(Class<?> type) {
        attached = (Logger) LoggerFactory.getLogger(type);
        logs.start();
        attached.addAppender(logs);
    }

    @AfterEach
    void release() {
        if (attached != null) {
            attached.detachAppender(logs);
        }
    }

    private void assertOnlyIdAndType(UUID id) {
        assertThat(logs.list).filteredOn(e -> e.getLevel() == Level.ERROR).singleElement().satisfies(event -> {
            assertThat(event.getFormattedMessage()).contains(id.toString()).contains("IllegalStateException")
                    .doesNotContain("Lilas").doesNotContain("Sylla").doesNotContain("Failing row");
            assertThat(event.getThrowableProxy()).as("aucune trace").isNull();
        });
    }

    @Test
    void departureListener_logsTheBidIdAndTheErrorTypeOnly_andDefersTheOthers() {
        capture(ShoppingDepartureListener.class);
        when(bids.findAcceptedShoppingBidIds(tripId)).thenReturn(List.of(first, second));
        when(deferral.deferIfNeeded(first, tripId)).thenThrow(new IllegalStateException(SENSITIVE));

        new ShoppingDepartureListener(bids, deferral).onTripDeparted(new AnnouncementInProgressEvent(tripId,
                UUID.randomUUID()));

        verify(deferral).deferIfNeeded(second, tripId);
        assertOnlyIdAndType(first);
    }

    @Test
    void catchUp_logsTheBidIdAndTheErrorTypeOnly() {
        capture(ShoppingDeferralCatchUpJob.class);
        ShoppingParcelRepository.DeferralCandidate candidate = mock(ShoppingParcelRepository.DeferralCandidate.class);
        when(candidate.getBidId()).thenReturn(first);
        when(candidate.getAnnouncementId()).thenReturn(tripId);
        when(parcels.findDeferralCandidates(any(Pageable.class))).thenReturn(List.of(candidate));
        when(parcels.findTripsHeldOnlyByDeferredParcels(anyCollection(), any(Pageable.class))).thenReturn(List.of());
        when(deferral.deferIfNeeded(first, tripId)).thenThrow(new IllegalStateException(SENSITIVE));

        new ShoppingDeferralCatchUpJob(parcels, deferral).catchUpAt(LocalDateTime.of(2026, 12, 12, 10, 35));

        assertOnlyIdAndType(first);
    }

    @Test
    void catchUp_logsTheTripIdAndTheErrorTypeOnly_whenTheCompletionCheckFails() {
        capture(ShoppingDeferralCatchUpJob.class);
        when(parcels.findDeferralCandidates(any(Pageable.class))).thenReturn(List.of());
        when(parcels.findTripsHeldOnlyByDeferredParcels(anyCollection(), any(Pageable.class)))
                .thenReturn(List.of(tripId));
        org.mockito.Mockito.doThrow(new IllegalStateException(SENSITIVE)).when(deferral)
                .requestCompletionCheck(tripId);

        new ShoppingDeferralCatchUpJob(parcels, deferral).catchUpAt(LocalDateTime.of(2026, 12, 12, 10, 35));

        assertOnlyIdAndType(tripId);
    }
}
