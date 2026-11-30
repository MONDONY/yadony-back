package com.yadony.api.config;

import com.yadony.api.common.AuditService;
import com.yadony.api.config.events.ChatPhoneSharingChangedEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.ApplicationEventPublisher;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Le changement du partage de numéro publie un événement (recopié ensuite dans Firestore). */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PlatformSettingsChatPhoneSharingEventTest {

    @Mock PlatformSettingRepository repository;
    @Mock PlatformSettingsCache cache;
    @Mock AuditService auditService;
    @Mock(answer = org.mockito.Answers.RETURNS_DEEP_STUBS) YadonyConfigProperties config;
    @Mock ApplicationEventPublisher publisher;

    private PlatformSettingsService service;

    @BeforeEach
    void setUp() {
        when(cache.all()).thenReturn(Map.of());
        when(config.commission()).thenReturn(new YadonyConfigProperties.Commission(new java.math.BigDecimal("0.05")));
        service = new PlatformSettingsService(repository, cache, auditService, config, false, false, "", false);
        service.setEventPublisher(publisher);
    }

    private void ligne(PlatformSettingKey key, String valeur) {
        when(repository.findBySettingKey(key.key()))
                .thenReturn(Optional.of(new PlatformSettingEntity(key.key(), valeur, key.type())));
    }

    @Test
    void allumage_publieVrai() {
        ligne(PlatformSettingKey.CHAT_PHONE_SHARING_ENABLED, "false");
        service.update(Map.of(PlatformSettingKey.CHAT_PHONE_SHARING_ENABLED, "true"), UUID.randomUUID());

        ArgumentCaptor<Object> event = ArgumentCaptor.forClass(Object.class);
        verify(publisher).publishEvent(event.capture());
        assertThat(event.getValue()).isEqualTo(new ChatPhoneSharingChangedEvent(true));
    }

    @Test
    void extinction_publieFaux() {
        ligne(PlatformSettingKey.CHAT_PHONE_SHARING_ENABLED, "true");
        service.update(Map.of(PlatformSettingKey.CHAT_PHONE_SHARING_ENABLED, "false"), UUID.randomUUID());

        ArgumentCaptor<Object> event = ArgumentCaptor.forClass(Object.class);
        verify(publisher).publishEvent(event.capture());
        assertThat(event.getValue()).isEqualTo(new ChatPhoneSharingChangedEvent(false));
    }

    /** Réenregistrer la même valeur republie : c'est la reprise quand la recopie Firestore a échoué. */
    @Test
    void valeurIdentique_republieQuandMeme_pourResynchroniser() {
        ligne(PlatformSettingKey.CHAT_PHONE_SHARING_ENABLED, "false");
        service.update(Map.of(PlatformSettingKey.CHAT_PHONE_SHARING_ENABLED, "false"), UUID.randomUUID());

        ArgumentCaptor<Object> event = ArgumentCaptor.forClass(Object.class);
        verify(publisher).publishEvent(event.capture());
        assertThat(event.getValue()).isEqualTo(new ChatPhoneSharingChangedEvent(false));
        // Aucune écriture ni audit : la valeur n'a pas changé.
        verify(repository, never()).save(any(PlatformSettingEntity.class));
    }

    @Test
    void autreCle_neSePublieRien() {
        ligne(PlatformSettingKey.FLIGHTS_ENABLED, "false");
        service.update(Map.of(PlatformSettingKey.FLIGHTS_ENABLED, "true"), UUID.randomUUID());
        verify(publisher, never()).publishEvent(any(Object.class));
    }

    @Test
    void sansPublisher_laMiseAJourFonctionneQuandMeme() {
        PlatformSettingsService nu =
                new PlatformSettingsService(repository, cache, auditService, config, false, false, "", false);
        ligne(PlatformSettingKey.CHAT_PHONE_SHARING_ENABLED, "false");
        nu.update(Map.of(PlatformSettingKey.CHAT_PHONE_SHARING_ENABLED, "true"), UUID.randomUUID());
        verify(repository).save(any(PlatformSettingEntity.class));
    }
}
