package com.yadony.api.notifications;

import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.shopping.events.ShoppingFirstOrderRecordedEvent;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Push au voyageur à la première commande de l'expéditeur : sa langue, aucun montant ni numéro, lien vers le colis. */
class ShoppingOrderNotificationListenerTest {

    private final NotificationDispatcher dispatcher = mock(NotificationDispatcher.class);
    private final ShoppingOrderNotificationListener listener = new ShoppingOrderNotificationListener(dispatcher);
    private final UUID bidId = UUID.randomUUID();
    private final UUID senderId = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();

    @Test
    void travelerIsToldInFrenchWithALinkToTheParcel() {
        when(dispatcher.messagesFor(travelerId)).thenReturn(TestMessages.fr());

        listener.onFirstOrder(new ShoppingFirstOrderRecordedEvent(bidId, senderId, travelerId));

        Map<String, String> data = Map.of("type", "SHOPPING_FIRST_ORDER", "bidId", bidId.toString());
        verify(dispatcher).notifyUser(travelerId, "Commande passée",
                "L'expéditeur a commandé son achat en ligne. Ouvrez le colis pour suivre son arrivée chez vous.", data);
    }

    @Test
    void travelerIsToldInEnglish() {
        when(dispatcher.messagesFor(travelerId)).thenReturn(TestMessages.en());

        listener.onFirstOrder(new ShoppingFirstOrderRecordedEvent(bidId, senderId, travelerId));

        verify(dispatcher).notifyUser(travelerId, "Order placed",
                "The sender has ordered their online purchase. Open the parcel to follow its arrival at your place.",
                Map.of("type", "SHOPPING_FIRST_ORDER", "bidId", bidId.toString()));
    }

    @Test
    void textsCarryNoAmountNoNumberNoEmDash() {
        for (var messages : new com.yadony.api.common.i18n.Messages[] {TestMessages.fr(), TestMessages.en()}) {
            String title = messages.get("notification.shopping-first-order.title");
            String body = messages.get("notification.shopping-first-order.body");
            assertThat(title + body).doesNotContain("—").doesNotContain("–").doesNotContain("€")
                    .doesNotContainPattern("\\d").doesNotStartWith("notification.");
        }
    }

    @Test
    void aFailedPushIsSwallowed() {
        when(dispatcher.messagesFor(travelerId)).thenReturn(TestMessages.fr());
        doThrow(new IllegalStateException("fcm")).when(dispatcher).notifyUser(any(), anyString(), anyString(), anyMap());

        listener.onFirstOrder(new ShoppingFirstOrderRecordedEvent(bidId, senderId, travelerId));
    }
}
