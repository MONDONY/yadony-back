package com.yadony.api.notifications;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.shopping.events.ShoppingReminderEvent;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Rappels J-2 et J-1 d'un achat pas encore reçu : l'expéditeur et le voyageur, chacun dans sa langue. */
class ShoppingReminderNotificationListenerTest {

    private final NotificationDispatcher dispatcher = mock(NotificationDispatcher.class);
    private final ShoppingReminderNotificationListener listener = new ShoppingReminderNotificationListener(dispatcher);
    private final UUID bidId = UUID.randomUUID();
    private final UUID senderId = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();

    private ShoppingReminderEvent event(int days) {
        return new ShoppingReminderEvent(bidId, senderId, travelerId, UUID.randomUUID(), days);
    }

    @Test
    void twoDaysBefore_bothAreToldInTheirOwnLanguage() {
        when(dispatcher.messagesFor(senderId)).thenReturn(TestMessages.fr());
        when(dispatcher.messagesFor(travelerId)).thenReturn(TestMessages.en());

        listener.onReminder(event(2));

        Map<String, String> data = Map.of("type", "SHOPPING_REMINDER", "bidId", bidId.toString());
        verify(dispatcher).notifyUser(senderId, "Votre achat n'est pas encore reçu",
                "Le voyageur part dans deux jours et n'a pas encore confirmé la réception de votre achat. "
                        + "Ouvrez le colis pour suivre la livraison.", data);
        verify(dispatcher).notifyUser(travelerId, "Purchase not received yet",
                "You leave in two days and have not yet confirmed the reception of a purchase. Once it arrives, "
                        + "confirm the reception from the parcel.", data);
    }

    @Test
    void oneDayBefore_usesTheTomorrowTexts() {
        when(dispatcher.messagesFor(senderId)).thenReturn(TestMessages.fr());
        when(dispatcher.messagesFor(travelerId)).thenReturn(TestMessages.fr());

        listener.onReminder(event(1));

        verify(dispatcher).notifyUser(senderId, "Départ demain",
                "Le voyageur part demain et n'a toujours pas confirmé la réception de votre achat. Sans réception "
                        + "avant son départ, le colis sera reporté.",
                Map.of("type", "SHOPPING_REMINDER", "bidId", bidId.toString()));
        verify(dispatcher).notifyUser(travelerId, "Départ demain",
                "Vous partez demain et n'avez toujours pas confirmé la réception d'un achat. Sans réception "
                        + "confirmée avant votre départ, le colis sera reporté.",
                Map.of("type", "SHOPPING_REMINDER", "bidId", bidId.toString()));
    }

    @Test
    void textsExistInBothLanguagesWithoutEmDashNorPersonalData() {
        for (Messages messages : new Messages[] {TestMessages.fr(), TestMessages.en()}) {
            for (String key : new String[] {"notification.shopping-reminder.sender.d2",
                    "notification.shopping-reminder.sender.d1", "notification.shopping-reminder.traveler.d2",
                    "notification.shopping-reminder.traveler.d1"}) {
                String text = messages.get(key + ".title") + messages.get(key + ".body");
                assertThat(text).doesNotContain("—").doesNotContain("–").doesNotContainPattern("\\d")
                        .doesNotContain("notification.shopping-reminder");
            }
        }
    }

    @Test
    void aFailingPushToTheSenderDoesNotPreventTheTravelerOne() {
        when(dispatcher.messagesFor(senderId)).thenReturn(TestMessages.fr());
        when(dispatcher.messagesFor(travelerId)).thenReturn(TestMessages.fr());
        doThrow(new IllegalStateException("push down")).when(dispatcher)
                .notifyUser(org.mockito.ArgumentMatchers.eq(senderId), anyString(), anyString(), anyMap());

        listener.onReminder(event(2));

        verify(dispatcher).notifyUser(org.mockito.ArgumentMatchers.eq(travelerId), anyString(), anyString(), anyMap());
    }

    @Test
    void nobodyIsNotifiedWithoutAnId_orWithAnUnknownDelay() {
        listener.onReminder(new ShoppingReminderEvent(bidId, null, null, UUID.randomUUID(), 2));
        listener.onReminder(event(3));

        verify(dispatcher, never()).notifyUser(any(UUID.class), anyString(), anyString(), anyMap());
    }
}
