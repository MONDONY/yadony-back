package com.yadony.api.shopping;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** {@code ShoppingGate.isDeferred} : un colis est reporté si et seulement si sa fiche porte {@code deferred_at}. */
@DisplayName("ShoppingGate.isDeferred : deferred_at fait foi, quel que soit l'état")
class ShoppingGateDeferredTest {

    private final ShoppingParcelRepository parcels = mock(ShoppingParcelRepository.class);
    private final ShoppingGateAdapter gate = new ShoppingGateAdapter(
            new ShoppingProperties(true, 2, 60, 30, 10, 25, true, true), parcels, mock(ShoppingParcelItemRepository.class),
            mock(ShoppingViewService.class), mock(ShoppingMerchantCatalog.class), uid -> true);
    private final UUID bidId = UUID.randomUUID();

    private void givenParcel(ShoppingParcelState state, LocalDateTime deferredAt) {
        ShoppingParcelEntity parcel = new ShoppingParcelEntity(bidId, "Zara", LocalDate.now().plusDays(3));
        parcel.setState(state);
        parcel.setDeferredAt(deferredAt);
        when(parcels.findByBidId(bidId)).thenReturn(Optional.of(parcel));
    }

    @Test
    void deferredStateAndProblemStateWithDeferredAtAreDeferred() {
        givenParcel(ShoppingParcelState.DEFERRED, LocalDateTime.now());
        assertThat(gate.isDeferred(bidId)).isTrue();

        givenParcel(ShoppingParcelState.PROBLEM, LocalDateTime.now());
        assertThat(gate.isDeferred(bidId)).isTrue();

        givenParcel(ShoppingParcelState.RECEIVED_DEFERRED, LocalDateTime.now());
        assertThat(gate.isDeferred(bidId)).isTrue();
    }

    @Test
    void withoutDeferredAtNothingIsDeferred() {
        givenParcel(ShoppingParcelState.CONSENTED, null);
        assertThat(gate.isDeferred(bidId)).isFalse();

        givenParcel(ShoppingParcelState.PROBLEM, null);
        assertThat(gate.isDeferred(bidId)).isFalse();
    }

    @Test
    void noParcelMeansNotDeferred() {
        when(parcels.findByBidId(bidId)).thenReturn(Optional.empty());

        assertThat(gate.isDeferred(bidId)).isFalse();
    }
}
