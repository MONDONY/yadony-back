package com.yadony.api.shopping;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.yadony.api.cancellation.events.TripCancelledEvent;
import com.yadony.api.matching.events.BidExpiredOnDepartureEvent;
import com.yadony.api.matching.events.BidRejectedEvent;
import com.yadony.api.matching.events.ParcelRefusedEvent;
import com.yadony.api.tracking.events.DeliveryConfirmedEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Chaque fin de colis passe par la clôture de la fiche, seulement pour un achat en ligne, sans jamais lever. */
@DisplayName("ShoppingBidClosedListener : toutes les fins de colis, achats en ligne seulement")
class ShoppingBidClosedListenerTest {

    private final ShoppingParcelRepository parcels = mock(ShoppingParcelRepository.class);
    private final ShoppingParcelClosure closure = mock(ShoppingParcelClosure.class);
    private final ShoppingBidClosedListener listener = new ShoppingBidClosedListener(parcels, closure);
    private final UUID bidId = UUID.randomUUID();

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(ShoppingBidClosedListener.class);

    @BeforeEach
    void captureLogs() {
        logs.start();
        logger.addAppender(logs);
        when(parcels.existsByBidId(bidId)).thenReturn(true);
    }

    @AfterEach
    void releaseLogs() {
        logger.detachAppender(logs);
    }

    @Test
    void everyEndingEventClosesTheShoppingFile() {
        listener.onBidRejected(new BidRejectedEvent(bidId, UUID.randomUUID(), "CANCELLED_BY_SENDER"));
        listener.onParcelRefused(new ParcelRefusedEvent(bidId, UUID.randomUUID(), UUID.randomUUID(), "Abîmé"));
        listener.onExpiredOnDeparture(new BidExpiredOnDepartureEvent(bidId, UUID.randomUUID(), UUID.randomUUID(),
                UUID.randomUUID()));
        listener.onDelivered(new DeliveryConfirmedEvent(bidId, UUID.randomUUID(), UUID.randomUUID()));

        verify(closure, org.mockito.Mockito.times(4)).closeIfEnded(bidId);
    }

    @Test
    void tripCancellationClosesEveryAffectedBid_andToleratesNoList() {
        UUID other = UUID.randomUUID();
        when(parcels.existsByBidId(other)).thenReturn(true);

        listener.onTripCancelled(new TripCancelledEvent(UUID.randomUUID(), UUID.randomUUID(), List.of(),
                "Vol annulé", List.of(bidId, other)));
        listener.onTripCancelled(new TripCancelledEvent(UUID.randomUUID(), UUID.randomUUID(), List.of(),
                "Vol annulé", null));

        verify(closure).closeIfEnded(bidId);
        verify(closure).closeIfEnded(other);
    }

    @Test
    void standardBidOrMissingId_neverOpensAClosure() {
        UUID standard = UUID.randomUUID();
        when(parcels.existsByBidId(standard)).thenReturn(false);

        listener.onBidRejected(new BidRejectedEvent(standard, UUID.randomUUID(), "CANCELLED_BY_SENDER"));
        listener.onBidRejected(new BidRejectedEvent(null, UUID.randomUUID(), "CANCELLED_BY_SENDER"));
        listener.onTripCancelled(new TripCancelledEvent(UUID.randomUUID(), UUID.randomUUID(), List.of(),
                "Vol annulé", Arrays.asList(null, standard)));

        verify(closure, never()).closeIfEnded(any());
    }

    @Test
    void aFailureIsLoggedWithTheBidIdAndTheErrorTypeOnly_andDoesNotStopTheOthers() {
        UUID other = UUID.randomUUID();
        when(parcels.existsByBidId(other)).thenReturn(true);
        doThrow(new IllegalStateException("Failing row contains (12 rue des Lilas, Fatou Sylla)"))
                .when(closure).closeIfEnded(bidId);

        listener.onTripCancelled(new TripCancelledEvent(UUID.randomUUID(), UUID.randomUUID(), List.of(),
                "Vol annulé", List.of(bidId, other)));

        verify(closure).closeIfEnded(other);
        assertThat(logs.list).filteredOn(e -> e.getLevel() == Level.ERROR).singleElement().satisfies(event -> {
            assertThat(event.getFormattedMessage()).contains(bidId.toString()).contains("IllegalStateException")
                    .doesNotContain("Lilas").doesNotContain("Sylla");
            assertThat(event.getThrowableProxy()).isNull();
        });
    }
}
