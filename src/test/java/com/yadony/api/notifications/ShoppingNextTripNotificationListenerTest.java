package com.yadony.api.notifications;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.shopping.events.ShoppingParcelMovedEvent;
import com.yadony.api.shopping.events.ShoppingWaitChosenEvent;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** Achat resté à quai : le voyageur apprend que le client attend, le client apprend la date de son nouveau voyage. */
class ShoppingNextTripNotificationListenerTest {

    private final NotificationDispatcher dispatcher = mock(NotificationDispatcher.class);
    private final ShoppingNextTripNotificationListener listener = new ShoppingNextTripNotificationListener(dispatcher);
    private final UUID bidId = UUID.randomUUID();
    private final UUID senderId = UUID.randomUUID();
    private final UUID travelerId = UUID.randomUUID();
    private final ShoppingParcelMovedEvent moved = new ShoppingParcelMovedEvent(bidId, senderId, travelerId,
            UUID.randomUUID(), LocalDate.of(2027, 2, 1));

    @Test
    void theTravelerAloneIsToldThatTheClientWaits() {
        when(dispatcher.messagesFor(travelerId)).thenReturn(TestMessages.fr());

        listener.onWaitChosen(new ShoppingWaitChosenEvent(bidId, senderId, travelerId));

        verify(dispatcher).messagesFor(travelerId);
        verify(dispatcher).notifyUser(travelerId, "Un achat attend votre prochain voyage",
                "L'expéditeur est d'accord pour attendre. Ouvrez le colis pour l'ajouter à votre prochain trajet.",
                Map.of("type", "SHOPPING_WAIT_CHOSEN", "bidId", bidId.toString()));
        verifyNoMoreInteractions(dispatcher);
    }

    @Test
    void theClientAloneIsToldTheNewDate() {
        when(dispatcher.messagesFor(senderId)).thenReturn(TestMessages.fr());

        listener.onMoved(moved);

        verify(dispatcher).messagesFor(senderId);
        verify(dispatcher).notifyUser(senderId, "Votre colis a un nouveau voyage",
                "Il part le 1er février 2027 avec le même voyageur, au même prix.",
                Map.of("type", "SHOPPING_NEXT_TRIP", "bidId", bidId.toString()));
        verifyNoMoreInteractions(dispatcher);
    }

    @Test
    void theDateIsWrittenInTheReadersLanguage() {
        when(dispatcher.messagesFor(senderId)).thenReturn(TestMessages.en());

        listener.onMoved(moved);

        verify(dispatcher).notifyUser(senderId, "Your parcel has a new trip",
                "It leaves on February 1, 2027 with the same traveler, at the same price.",
                Map.of("type", "SHOPPING_NEXT_TRIP", "bidId", bidId.toString()));
    }

    @Test
    void bothTypesFollowASwitchAndOpenTheParcel() {
        assertThat(NotificationPrefsService.TYPE_TO_PREF.get("SHOPPING_WAIT_CHOSEN")).isEqualTo("pushMyTrips");
        assertThat(NotificationPrefsService.TYPE_TO_PREF.get("SHOPPING_NEXT_TRIP")).isEqualTo("pushActivityBids");
        for (String type : new String[] {"SHOPPING_WAIT_CHOSEN", "SHOPPING_NEXT_TRIP"}) {
            assertThat(NotificationDeeplink.of(type, Map.of("bidId", bidId.toString())))
                    .hasValueSatisfying(link -> assertThat(link).endsWith("bids/" + bidId));
        }
    }

    @Test
    void aFailedPushNeverPropagates_andADeletedAccountIsSkipped() {
        when(dispatcher.messagesFor(senderId)).thenReturn(TestMessages.en());
        doThrow(new IllegalStateException("fcm")).when(dispatcher)
                .notifyUser(any(), anyString(), anyString(), anyMap());

        assertThatCode(() -> listener.onMoved(moved)).doesNotThrowAnyException();
        assertThatCode(() -> listener.onWaitChosen(new ShoppingWaitChosenEvent(bidId, senderId, null)))
                .doesNotThrowAnyException();
    }

    @Test
    void textsNeverUseAnEmDash() {
        for (Messages m : new Messages[] {TestMessages.fr(), TestMessages.en()}) {
            for (String key : new String[] {"shopping-wait-chosen", "shopping-next-trip"}) {
                assertThat(m.get("notification." + key + ".title") + m.get("notification." + key + ".body", "x"))
                        .doesNotContain("—").doesNotContain("notification.");
            }
        }
    }
}
