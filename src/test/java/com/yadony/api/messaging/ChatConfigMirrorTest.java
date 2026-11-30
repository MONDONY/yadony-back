package com.yadony.api.messaging;

import com.yadony.api.config.PlatformSettingsService;
import com.yadony.api.config.events.ChatPhoneSharingChangedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Recopie du réglage dans Firestore : les règles Firestore font foi pour l'envoi. */
@ExtendWith(MockitoExtension.class)
class ChatConfigMirrorTest {

    @Mock FirestoreService firestore;
    @Mock PlatformSettingsService settings;

    @Test
    void evenementVrai_ecritVrai() {
        new ChatConfigMirror(firestore, settings).onChanged(new ChatPhoneSharingChangedEvent(true));
        verify(firestore).setChatPhoneSharing(true);
    }

    @Test
    void evenementFaux_ecritFaux() {
        new ChatConfigMirror(firestore, settings).onChanged(new ChatPhoneSharingChangedEvent(false));
        verify(firestore).setChatPhoneSharing(false);
    }

    @Test
    void echecFirestore_neRemontePas() {
        doThrow(new RuntimeException("firestore down")).when(firestore).setChatPhoneSharing(true);
        ChatConfigMirror mirror = new ChatConfigMirror(firestore, settings);
        assertThatCode(() -> mirror.onChanged(new ChatPhoneSharingChangedEvent(true))).doesNotThrowAnyException();
    }

    @Test
    void demarrage_resynchroniseLaValeurCourante() {
        when(settings.chatPhoneSharingEnabled()).thenReturn(true);
        new ChatConfigMirror(firestore, settings).syncOnStartup();
        verify(firestore).setChatPhoneSharing(true);
    }

    @Test
    void demarrage_lectureDuReglageEnEchec_neBloquePasLeDemarrage() {
        when(settings.chatPhoneSharingEnabled()).thenThrow(new RuntimeException("base indisponible"));
        ChatConfigMirror mirror = new ChatConfigMirror(firestore, settings);
        assertThatCode(mirror::syncOnStartup).doesNotThrowAnyException();
    }

    @Test
    void demarrage_echecFirestore_neBloquePasLeDemarrage() {
        when(settings.chatPhoneSharingEnabled()).thenReturn(false);
        doThrow(new RuntimeException("firestore down")).when(firestore).setChatPhoneSharing(false);
        ChatConfigMirror mirror = new ChatConfigMirror(firestore, settings);
        assertThatCode(mirror::syncOnStartup).doesNotThrowAnyException();
    }
}
