package com.yadony.api.notifications;

import com.google.firebase.ErrorCode;
import com.google.firebase.messaging.FirebaseMessaging;
import com.google.firebase.messaging.FirebaseMessagingException;
import com.google.firebase.messaging.Message;
import com.google.firebase.messaging.MessagingErrorCode;
import com.yadony.api.common.supervision.ObservedService;
import com.yadony.api.common.supervision.ServiceCalls;
import com.yadony.api.common.supervision.ServiceHealth.State;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FcmProbeTest {

    private final Message message = Message.builder().setTopic("t").build();

    @BeforeEach
    @AfterEach
    void reset() {
        ServiceCalls.reset();
    }

    private static FirebaseMessagingException error(MessagingErrorCode code, ErrorCode general) {
        FirebaseMessagingException e = mock(FirebaseMessagingException.class);
        when(e.getMessagingErrorCode()).thenReturn(code);
        when(e.getErrorCode()).thenReturn(general);
        return e;
    }

    private static State state() {
        return ServiceCalls.health(ObservedService.NOTIFICATIONS).state();
    }

    @Test
    @DisplayName("la vérification est un envoi à blanc : rien n'est délivré")
    void probeIsDryRun() throws Exception {
        FirebaseMessaging messaging = mock(FirebaseMessaging.class);
        try (MockedStatic<FirebaseMessaging> fcm = mockStatic(FirebaseMessaging.class)) {
            fcm.when(FirebaseMessaging::getInstance).thenReturn(messaging);
            FcmProbe probe = new FcmProbe();
            ServiceCalls.runProbe(probe);
            assertThat(state()).isEqualTo(State.UP);

            FirebaseMessagingException refused = error(null, ErrorCode.UNAUTHENTICATED);
            when(messaging.send(any(Message.class), eq(true))).thenThrow(refused);
            ServiceCalls.runProbe(probe);
        }
        verify(messaging, org.mockito.Mockito.times(2)).send(any(Message.class), eq(true));
        assertThat(ServiceCalls.health(ObservedService.NOTIFICATIONS).lastFailureCode()).isEqualTo("UNAUTHENTICATED");
        assertThat(ServiceCalls.health(ObservedService.NOTIFICATIONS).totalCalls()).isZero();
        assertThat(new FcmProbe().service()).isEqualTo(ObservedService.NOTIFICATIONS);
    }

    @Test
    @DisplayName("jeton périmé : Firebase marche ; clé refusée : échec")
    void staleTokenIsNotAnOutage() throws Exception {
        FirebaseMessaging messaging = mock(FirebaseMessaging.class);
        FirebaseMessagingException stale = error(MessagingErrorCode.UNREGISTERED, ErrorCode.NOT_FOUND);
        FirebaseMessagingException refused = error(MessagingErrorCode.THIRD_PARTY_AUTH_ERROR, ErrorCode.UNAUTHENTICATED);
        try (MockedStatic<FirebaseMessaging> fcm = mockStatic(FirebaseMessaging.class)) {
            fcm.when(FirebaseMessaging::getInstance).thenReturn(messaging);
            when(messaging.send(message)).thenReturn("id").thenThrow(stale).thenThrow(refused);

            assertThat(FcmCalls.send(message)).isEqualTo("id");
            assertThatThrownBy(() -> FcmCalls.send(message)).isSameAs(stale);
            assertThat(state()).isEqualTo(State.UP);
            assertThatThrownBy(() -> FcmCalls.send(message)).isSameAs(refused);
        }
        assertThat(state()).isEqualTo(State.UNSTABLE);
    }
}
