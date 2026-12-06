package com.yadony.api.externalparcels;

import com.yadony.api.auth.events.UserPhoneAttachedEvent;
import com.yadony.api.auth.events.UserRegisteredEvent;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Rattrapage des colis hors Yadony : les deux événements d'auth déclenchent le rattachement, jamais d'erreur en retour. */
class ExternalParcelCatchUpListenerTest {

    private final ExternalParcelLinker linker = mock(ExternalParcelLinker.class);
    private final ExternalParcelCatchUpListener listener = new ExternalParcelCatchUpListener(linker);
    private final UUID userId = UUID.randomUUID();

    @Test
    void registration_catchesUp() {
        when(linker.catchUp(userId)).thenReturn(2);

        listener.onUserRegistered(new UserRegisteredEvent(userId, "uid"));

        verify(linker).catchUp(userId);
    }

    @Test
    void phoneAttached_catchesUp() {
        listener.onPhoneAttached(new UserPhoneAttachedEvent(userId));

        verify(linker).catchUp(userId);
    }

    @Test
    void failure_isSwallowed() {
        when(linker.catchUp(userId)).thenThrow(new IllegalStateException("Firebase injoignable"));

        assertThatCode(() -> listener.onUserRegistered(new UserRegisteredEvent(userId, "uid")))
                .doesNotThrowAnyException();
    }
}
