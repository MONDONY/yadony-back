package com.yadony.api.smsotp;

import com.yadony.api.notifications.WhatsAppMessageStatusEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("WhatsAppCodeStatusListener")
class WhatsAppCodeStatusListenerTest {

    private static final String ID = "wamid.ABC";

    private final SmsOtpRepository repository = mock(SmsOtpRepository.class);
    private final WhatsAppCodeStatusListener listener = new WhatsAppCodeStatusListener(repository);

    @BeforeEach
    void noWaiting() {
        listener.setLookupDelay(Duration.ZERO);
    }

    @Test
    @DisplayName("message connu → état et erreur enregistrés")
    void known_recorded() {
        when(repository.existsByProviderMessageId(ID)).thenReturn(true);

        listener.onStatus(new WhatsAppMessageStatusEvent(ID, "failed", 131026));

        verify(repository).recordDelivery(ID, CodeDeliveryStatus.FAILED, 131026, CodeDeliveryStatus.FAILED.replaceable());
    }

    @Test
    @DisplayName("avis arrivé avant la validation de l'envoi → retrouvé au deuxième essai")
    void earlyNotice_foundOnSecondLookup() {
        when(repository.existsByProviderMessageId(ID)).thenReturn(false, true);

        listener.onStatus(new WhatsAppMessageStatusEvent(ID, "delivered", null));

        verify(repository, times(1)).recordDelivery(any(), any(), any(), any());
    }

    @Test
    @DisplayName("message jamais retrouvé → abandon après 3 essais, sans erreur")
    void unknown_givesUp() {
        listener.onStatus(new WhatsAppMessageStatusEvent(ID, "delivered", null));

        verify(repository, times(3)).existsByProviderMessageId(ID);
        verify(repository, never()).recordDelivery(any(), any(), any(), any());
    }

    @Test
    @DisplayName("statut qui ne nous concerne pas → ignoré")
    void otherStatus_ignored() {
        listener.onStatus(new WhatsAppMessageStatusEvent(ID, "played", null));

        verifyNoInteractions(repository);
    }

    @Test
    @DisplayName("arrêt du serveur pendant l'attente → on sort, interruption conservée")
    void interrupted_stops() {
        Thread.currentThread().interrupt();

        listener.onStatus(new WhatsAppMessageStatusEvent(ID, "delivered", null));

        assertThat(Thread.interrupted()).isTrue();
        verify(repository, times(1)).existsByProviderMessageId(ID);
    }
}
