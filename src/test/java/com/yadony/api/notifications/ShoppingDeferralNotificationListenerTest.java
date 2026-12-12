package com.yadony.api.notifications;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.shopping.events.ShoppingParcelDeferredEvent;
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

/** Pushs du report d'un achat au départ du trajet : l'expéditeur et le voyageur, chacun dans sa langue. */
class ShoppingDeferralNotificationListenerTest {

    private final NotificationDispatcher dispatcher = mock(NotificationDispatcher.class);
    private final ShoppingDeferralNotificationListener listener = new ShoppingDeferralNotificationListener(dispatcher);
    private final UUID bidId = UUID.randomUUID();
    private final UUID senderId = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();
    private final ShoppingParcelDeferredEvent event =
            new ShoppingParcelDeferredEvent(bidId, senderId, travelerId, UUID.randomUUID());

    @Test
    void bothPartiesAreToldInTheirOwnLanguage() {
        when(dispatcher.messagesFor(senderId)).thenReturn(TestMessages.fr());
        when(dispatcher.messagesFor(travelerId)).thenReturn(TestMessages.en());

        listener.onDeferred(event);

        verify(dispatcher).notifyUser(senderId, "Achat reporté",
                "Votre achat n'était pas encore arrivé chez le voyageur à son départ. Il est reporté, et vous "
                        + "pouvez l'annuler sans frais. Ouvrez le colis pour voir vos options.",
                Map.of("type", "SHOPPING_DEFERRED", "bidId", bidId.toString()));
        verify(dispatcher).notifyUser(travelerId, "Purchase postponed",
                "You left before receiving a sender's purchase. The parcel is postponed: there is nothing to do, "
                        + "and it no longer counts in your trip.",
                Map.of("type", "SHOPPING_DEFERRED_TRAVELER", "bidId", bidId.toString()));
    }

    @Test
    void textsExistInBothLanguagesWithoutEmDashNorPersonalData() {
        for (Messages messages : new Messages[] {TestMessages.fr(), TestMessages.en()}) {
            for (String key : new String[] {"notification.shopping-deferred.sender",
                    "notification.shopping-deferred.traveler"}) {
                String text = messages.get(key + ".title") + messages.get(key + ".body");
                assertThat(text).doesNotContain("—").doesNotContain("–").doesNotContainPattern("\\d")
                        .doesNotStartWith("notification.").doesNotContain("notification.shopping-deferred");
            }
        }
    }

    @Test
    void aFailingPushToTheSenderDoesNotPreventTheTravelerOne() {
        when(dispatcher.messagesFor(senderId)).thenReturn(TestMessages.fr());
        when(dispatcher.messagesFor(travelerId)).thenReturn(TestMessages.fr());
        doThrow(new IllegalStateException("push down")).when(dispatcher)
                .notifyUser(any(UUID.class), anyString(), anyString(), anyMap());

        listener.onDeferred(event);

        verify(dispatcher).notifyUser(any(UUID.class), anyString(), anyString(),
                org.mockito.ArgumentMatchers.eq(Map.of("type", "SHOPPING_DEFERRED_TRAVELER",
                        "bidId", bidId.toString())));
    }

    @Test
    void nobodyIsNotifiedWithoutAnId() {
        listener.onDeferred(new ShoppingParcelDeferredEvent(bidId, null, null, UUID.randomUUID()));

        verify(dispatcher, never()).notifyUser(any(UUID.class), anyString(), anyString(), anyMap());
    }

    @Test
    void travelerFrenchTextIsGenderNeutral() {
        Messages fr = TestMessages.fr();

        assertThat(fr.get("notification.shopping-deferred.traveler.body"))
                .isEqualTo("Votre trajet a démarré avant la réception de l'achat d'un expéditeur. Le colis est "
                        + "reporté : vous n'avez rien à faire, il ne compte plus dans votre trajet.")
                .doesNotContain("parti");
    }
}
