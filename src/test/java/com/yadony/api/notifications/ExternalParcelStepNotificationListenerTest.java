package com.yadony.api.notifications;

import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.externalparcels.events.ExternalParcelStepEvent;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Push d'étape d'un colis hors Yadony : seuls les comptes rattachés, chacun avec son type et sa langue. */
class ExternalParcelStepNotificationListenerTest {

    private final NotificationDispatcher dispatcher = mock(NotificationDispatcher.class);
    private final ExternalParcelStepNotificationListener listener = new ExternalParcelStepNotificationListener(dispatcher);
    private final UUID parcelId = UUID.randomUUID();
    private final UUID sender = UUID.randomUUID();
    private final UUID recipient = UUID.randomUUID();

    @Test
    void senderAndRecipient_eachGetTheirTypeInTheirLanguage() {
        when(dispatcher.messagesFor(sender)).thenReturn(TestMessages.fr());
        when(dispatcher.messagesFor(recipient)).thenReturn(TestMessages.en());

        listener.onStep(new ExternalParcelStepEvent(parcelId, "DON-ABCD1234", ExternalParcelStepEvent.ARRIVED,
                sender, recipient));

        verify(dispatcher).notifyUser(sender, "Colis arrivé", "Le colis DON-ABCD1234 est arrivé à destination.",
                Map.of("type", "EXTERNAL_PARCEL_UPDATE", "externalParcelId", parcelId.toString(), "step", "arrived"));
        verify(dispatcher).notifyUser(recipient, "Parcel arrived", "Parcel DON-ABCD1234 has arrived at its destination.",
                Map.of("type", "EXTERNAL_PARCEL_RECIPIENT_UPDATE", "externalParcelId", parcelId.toString(),
                        "step", "arrived"));
    }

    @Test
    void onlyLinkedAccountsAreNotified() {
        when(dispatcher.messagesFor(recipient)).thenReturn(TestMessages.fr());

        listener.onStep(new ExternalParcelStepEvent(parcelId, "DON-ABCD1234", ExternalParcelStepEvent.DELIVERED,
                null, recipient));

        verify(dispatcher).notifyUser(eq(recipient), eq("Colis livré"), anyString(), anyMap());
        verify(dispatcher, never()).messagesFor(sender);
    }

    @Test
    void sameAccountOnBothSides_isNotifiedOnce() {
        when(dispatcher.messagesFor(sender)).thenReturn(TestMessages.fr());

        listener.onStep(new ExternalParcelStepEvent(parcelId, "DON-ABCD1234", ExternalParcelStepEvent.RETURNED,
                sender, sender));

        verify(dispatcher).notifyUser(eq(sender), anyString(), anyString(), anyMap());
    }

    @Test
    void everyStepHasItsTexts() {
        when(dispatcher.messagesFor(sender)).thenReturn(TestMessages.fr());
        for (String step : new String[] {ExternalParcelStepEvent.HANDED_OVER, ExternalParcelStepEvent.ARRIVED,
                ExternalParcelStepEvent.DELIVERED, ExternalParcelStepEvent.RETURNED, ExternalParcelStepEvent.CANCELLED}) {
            listener.onStep(new ExternalParcelStepEvent(parcelId, "DON-ABCD1234", step, sender, null));
        }
        verify(dispatcher, org.mockito.Mockito.times(5)).notifyUser(eq(sender), anyString(), anyString(), anyMap());
        // Une clé absente rendrait la clé elle-même : aucun texte ne commence par « notification. ».
        verify(dispatcher, never()).notifyUser(any(), org.mockito.ArgumentMatchers.startsWith("notification."),
                anyString(), anyMap());
        verify(dispatcher, never()).notifyUser(any(), anyString(),
                org.mockito.ArgumentMatchers.startsWith("notification."), anyMap());
    }

    @Test
    void aFailedPush_isSwallowed() {
        when(dispatcher.messagesFor(sender)).thenReturn(TestMessages.fr());
        doThrow(new IllegalStateException("fcm")).when(dispatcher).notifyUser(any(), anyString(), anyString(), anyMap());

        listener.onStep(new ExternalParcelStepEvent(parcelId, "DON-ABCD1234", ExternalParcelStepEvent.CANCELLED,
                sender, null));
    }
}
