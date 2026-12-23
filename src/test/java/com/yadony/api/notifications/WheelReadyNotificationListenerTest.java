package com.yadony.api.notifications;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.common.rewards.WheelReadyEvent;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** « Roue prête » : push seul. Ni feed, ni e-mail, ni SMS : le dispatcher ne sert qu'à la langue. */
class WheelReadyNotificationListenerTest {

    private final NotificationDispatcher dispatcher = mock(NotificationDispatcher.class);
    private final FcmService fcm = mock(FcmService.class);
    private final WheelReadyNotificationListener listener = new WheelReadyNotificationListener(dispatcher, fcm);
    private final UUID userId = UUID.randomUUID();
    private static final Map<String, String> DATA =
            Map.of("type", "WHEEL_READY", "route", "/profile/wheel?kind=normal");

    private void send(Messages messages) {
        when(dispatcher.messagesFor(userId)).thenReturn(messages);
        listener.onWheelReady(new WheelReadyEvent(userId, UUID.randomUUID()));
    }

    @Test
    void pushSeul_dansLaLangueDeLaPersonne() {
        send(TestMessages.fr());
        verify(fcm).sendToUser(userId, "La roue est prête", "Vos chances sont de retour : tournez la roue.", DATA);
        send(TestMessages.en());
        verify(fcm).sendToUser(userId, "The wheel is ready", "Your chances are back: spin the wheel.", DATA);
        verify(dispatcher, org.mockito.Mockito.times(2)).messagesFor(userId);
        verifyNoMoreInteractions(dispatcher, fcm);
    }

    @Test
    void pushEnEchec_journaliseSansErreur() {
        when(fcm.sendToUser(any(), any(), any(), any())).thenThrow(new IllegalStateException("FCM"));
        assertThatCode(() -> send(TestMessages.fr())).doesNotThrowAnyException();
    }
}
