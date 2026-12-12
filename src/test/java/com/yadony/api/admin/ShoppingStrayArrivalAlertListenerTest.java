package com.yadony.api.admin;

import com.yadony.api.shopping.events.ShoppingStrayArrivalEvent;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** Carton arrivé après l'annulation : une alerte au support par colis, rien de personnel, échec d'alerte avalé. */
class ShoppingStrayArrivalAlertListenerTest {

    @Test
    @SuppressWarnings("unchecked")
    void raisesOneWarningPerBid_withOnlyIds_andSwallowsFailures() {
        AdminAlertEscalator escalator = mock(AdminAlertEscalator.class);
        ShoppingStrayArrivalAlertListener listener = new ShoppingStrayArrivalAlertListener(escalator);
        UUID bid = UUID.randomUUID();
        UUID sender = UUID.randomUUID();
        UUID traveler = UUID.randomUUID();
        ShoppingStrayArrivalEvent event = new ShoppingStrayArrivalEvent(bid, sender, traveler);

        listener.onStrayArrival(event);

        String type = ShoppingStrayArrivalAlertListener.ALERT_PREFIX + bid;
        assertThat(type.length()).isLessThanOrEqualTo(AdminAlertEscalator.TYPE_MAX_LENGTH);
        ArgumentCaptor<Map<String, Object>> context = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(escalator).raiseOnce(eq(type), eq("WARN"), detail.capture(), context.capture());
        assertThat(context.getValue()).containsEntry("bidId", bid.toString())
                .containsEntry("senderId", sender.toString()).containsEntry("travelerId", traveler.toString());
        assertThat(detail.getValue()).contains(bid.toString()).doesNotContain("—");

        doThrow(new IllegalStateException("base indisponible")).when(escalator)
                .raiseOnce(anyString(), anyString(), anyString(), any(Map.class));
        listener.onStrayArrival(event);
    }
}
