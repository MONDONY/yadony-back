package com.yadony.api.notifications;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.shopping.events.ShoppingParcelReceivedEvent;
import com.yadony.api.shopping.events.ShoppingProblemReportedEvent;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Pushs à l'expéditeur après la réception de son achat : reçu ou problème, dans sa langue, lien vers le colis. */
class ShoppingReceptionNotificationListenerTest {

    private final NotificationDispatcher dispatcher = mock(NotificationDispatcher.class);
    private final ShoppingReceptionNotificationListener listener =
            new ShoppingReceptionNotificationListener(dispatcher);
    private final UUID bidId = UUID.randomUUID();
    private final UUID senderId = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();

    private ShoppingParcelReceivedEvent received() {
        return new ShoppingParcelReceivedEvent(bidId, senderId, travelerId, new BigDecimal("2.5"),
                new BigDecimal("1"));
    }

    private ShoppingProblemReportedEvent problem() {
        return new ShoppingProblemReportedEvent(bidId, senderId, travelerId, "DAMAGED");
    }

    @Test
    void senderIsToldTheParcelWasReceivedInFrench() {
        when(dispatcher.messagesFor(senderId)).thenReturn(TestMessages.fr());

        listener.onReceived(received());

        verify(dispatcher).notifyUser(senderId, "Achat reçu",
                "Le voyageur a reçu votre achat. Ouvrez le colis pour voir les photos.",
                Map.of("type", "SHOPPING_RECEIVED", "bidId", bidId.toString()));
    }

    @Test
    void senderIsToldTheParcelWasReceivedInEnglish() {
        when(dispatcher.messagesFor(senderId)).thenReturn(TestMessages.en());

        listener.onReceived(received());

        verify(dispatcher).notifyUser(senderId, "Purchase received",
                "The traveler received your purchase. Open the parcel to see the photos.",
                Map.of("type", "SHOPPING_RECEIVED", "bidId", bidId.toString()));
    }

    /** Le texte anglais dépassait de trois caractères ce qu'une notification affiche. */
    @Test
    void theReceptionTextFitsANotificationInBothLanguages() {
        NotificationCapsPolicy caps = new NotificationCapsPolicy(NotificationCapsPolicy.Mode.STRICT);
        for (Messages m : List.of(TestMessages.fr(), TestMessages.en())) {
            caps.check("SHOPPING_RECEIVED", m.get("notification.shopping-received.title"),
                    m.get("notification.shopping-received.body"));
        }
    }

    @Test
    void senderIsToldOfAProblemInFrenchAndEnglish() {
        when(dispatcher.messagesFor(senderId)).thenReturn(TestMessages.fr());
        listener.onProblem(problem());
        verify(dispatcher).notifyUser(senderId, "Problème avec votre achat",
                "Le voyageur a signalé un problème à la réception de votre achat. Ouvrez le colis pour le voir.",
                Map.of("type", "SHOPPING_PROBLEM", "bidId", bidId.toString()));

        when(dispatcher.messagesFor(senderId)).thenReturn(TestMessages.en());
        listener.onProblem(problem());
        verify(dispatcher).notifyUser(senderId, "Problem with your purchase",
                "The traveler reported a problem when receiving your purchase. Open the parcel to see it.",
                Map.of("type", "SHOPPING_PROBLEM", "bidId", bidId.toString()));
    }

    @Test
    void textsCarryNoWeightNoReasonNoEmDash() {
        for (Messages messages : new Messages[] {TestMessages.fr(), TestMessages.en()}) {
            for (String key : new String[] {"notification.shopping-received", "notification.shopping-problem"}) {
                String text = messages.get(key + ".title") + messages.get(key + ".body");
                assertThat(text).doesNotContain("—").doesNotContain("–").doesNotContain("DAMAGED")
                        .doesNotContainPattern("\\d").doesNotStartWith("notification.");
            }
        }
    }

    @Test
    void noSenderNoPush() {
        listener.onReceived(new ShoppingParcelReceivedEvent(bidId, null, travelerId, BigDecimal.ONE, BigDecimal.ONE));
        listener.onProblem(new ShoppingProblemReportedEvent(bidId, null, travelerId, "OTHER"));

        verifyNoInteractions(dispatcher);
    }

    @Test
    void aFailedPushIsSwallowed() {
        when(dispatcher.messagesFor(senderId)).thenReturn(TestMessages.fr());
        doThrow(new IllegalStateException("fcm")).when(dispatcher).notifyUser(any(), anyString(), anyString(), anyMap());

        listener.onReceived(received());
        listener.onProblem(problem());
    }
}
