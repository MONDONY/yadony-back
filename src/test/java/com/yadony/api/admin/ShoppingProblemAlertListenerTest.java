package com.yadony.api.admin;

import com.yadony.api.shopping.events.ShoppingParcelReceivedEvent;
import com.yadony.api.shopping.events.ShoppingProblemReportedEvent;
import com.yadony.api.shopping.events.ShoppingStrayArrivalEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** Problème signalé à la réception d'un achat en ligne : l'équipe est prévenue, une fois par colis. */
class ShoppingProblemAlertListenerTest {

    private final AdminAlertEscalator escalator = mock(AdminAlertEscalator.class);
    private final ShoppingProblemAlertListener listener = new ShoppingProblemAlertListener(escalator);
    private final UUID bid = UUID.randomUUID();
    private final UUID sender = UUID.randomUUID();
    private final UUID traveler = UUID.randomUUID();
    private final String type = "SHOPPING_PROBLEM_" + bid;

    @Test
    @DisplayName("une alerte par colis, avec les identifiants et le motif codé, rien d'autre")
    @SuppressWarnings("unchecked")
    void raisesOneWarningPerBid() {
        listener.onProblem(new ShoppingProblemReportedEvent(bid, sender, traveler, "MISSING_OR_DIFFERENT"));

        assertThat(type.length()).isLessThanOrEqualTo(AdminAlertEscalator.TYPE_MAX_LENGTH);
        ArgumentCaptor<Map<String, Object>> context = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<String> detail = ArgumentCaptor.forClass(String.class);
        verify(escalator).raiseOnce(eq(type), eq("WARN"), detail.capture(), context.capture());
        assertThat(context.getValue()).containsExactlyInAnyOrderEntriesOf(Map.of("bidId", bid.toString(),
                "senderId", sender.toString(), "travelerId", traveler.toString(), "reason", "MISSING_OR_DIFFERENT"));
        assertThat(detail.getValue()).contains(bid.toString()).contains("article manquant ou différent")
                .doesNotContain("—");
    }

    @Test
    @DisplayName("réception conforme ensuite : l'alerte du colis se ferme seule")
    void conformReceptionClosesTheAlert() {
        listener.onReceived(new ShoppingParcelReceivedEvent(bid, sender, traveler, BigDecimal.ONE, BigDecimal.ONE));

        verify(escalator).resolveOpen(type);
    }

    @Test
    @DisplayName("colis refusé ou annulé ensuite : l'alerte « carton à rendre » prend le relais, celle du problème se ferme")
    void endedParcelClosesTheAlert() {
        listener.onStrayArrival(new ShoppingStrayArrivalEvent(bid, sender, traveler));

        verify(escalator).resolveOpen(type);
    }

    @Test
    @DisplayName("panne d'alerte : jamais d'exception vers la réception déjà enregistrée")
    @SuppressWarnings("unchecked")
    void failuresAreSwallowed() {
        doThrow(new IllegalStateException("base indisponible")).when(escalator)
                .raiseOnce(anyString(), anyString(), anyString(), any(Map.class));
        doThrow(new IllegalStateException("base indisponible")).when(escalator).resolveOpen(anyString());

        assertThatCode(() -> {
            listener.onProblem(new ShoppingProblemReportedEvent(bid, sender, null, null));
            listener.onReceived(new ShoppingParcelReceivedEvent(bid, sender, traveler, null, null));
            listener.onStrayArrival(new ShoppingStrayArrivalEvent(bid, sender, null));
        }).doesNotThrowAnyException();
    }
}
