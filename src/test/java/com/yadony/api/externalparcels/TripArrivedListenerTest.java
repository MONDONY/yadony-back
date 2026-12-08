package com.yadony.api.externalparcels;

import com.yadony.api.matching.events.TripArrivedEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TripArrivedListenerTest {

    private final ExternalParcelService service = mock(ExternalParcelService.class);
    private final TripArrivedListener listener = new TripArrivedListener(service);
    private final UUID tripId = UUID.randomUUID();
    private final List<TripArrivedEvent.BidTarget> oneParcel =
            List.of(new TripArrivedEvent.BidTarget(UUID.randomUUID(), UUID.randomUUID()));

    @Test
    @DisplayName("« Je suis arrivé » : les colis hors Yadony encore chez le voyageur arrivent avec le trajet")
    void wholeTripArrival_arrivesExternalParcels() {
        listener.onTripArrived(new TripArrivedEvent(tripId, oneParcel));

        verify(service).arriveWithTrip(tripId);
    }

    @Test
    @DisplayName("un seul colis Yadony lu au magasin d'arrivée : les colis hors Yadony ne bougent pas")
    void singleParcelArrival_leavesExternalParcelsAlone() {
        listener.onTripArrived(TripArrivedEvent.singleParcel(tripId, oneParcel.get(0)));

        verifyNoInteractions(service);
    }

    @Test
    @DisplayName("un échec est journalisé, jamais propagé")
    void failure_isNotPropagated() {
        when(service.arriveWithTrip(tripId)).thenThrow(new IllegalStateException("base indisponible"));

        assertThatCode(() -> listener.onTripArrived(new TripArrivedEvent(tripId, List.of())))
                .doesNotThrowAnyException();
    }
}
