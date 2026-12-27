package com.yadony.api.auth;

import com.yadony.api.auth.events.UserSeenEvent;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UserActivityServiceTest {

    private final UserRepository userRepository = mock(UserRepository.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-10-01T09:00:00Z"), ZoneOffset.UTC);
    private final UserActivityService service = new UserActivityService(userRepository, clock);

    @Test
    void ouvertureDeLApp_enregistreLaDerniereConnexion() {
        UUID id = UUID.randomUUID();

        service.onUserSeen(new UserSeenEvent(id));

        verify(userRepository).touchLastSeen(id, LocalDateTime.of(2026, 10, 1, 9, 0));
    }

    @Test
    void ouverturesRapprochees_uneSeuleEcriture() {
        UUID id = UUID.randomUUID();

        service.onUserSeen(new UserSeenEvent(id));
        service.onUserSeen(new UserSeenEvent(id));
        service.onUserSeen(new UserSeenEvent(UUID.randomUUID()));

        verify(userRepository, times(1)).touchLastSeen(eq(id), any());
        verify(userRepository, times(2)).touchLastSeen(any(), any());
    }

    @Test
    void echecDEcriture_nEmpechePasLaConnexionEtSeraRetente() {
        UUID id = UUID.randomUUID();
        when(userRepository.touchLastSeen(eq(id), any()))
                .thenThrow(new IllegalStateException("base indisponible"))
                .thenReturn(1);

        service.onUserSeen(new UserSeenEvent(id));
        service.onUserSeen(new UserSeenEvent(id));

        verify(userRepository, times(2)).touchLastSeen(eq(id), any());
    }

    // ── Signal de présence (messagerie) ─────────────────────────────────────

    private final AtomicLong nanos = new AtomicLong();
    private final UserActivityService presence = new UserActivityService(userRepository, clock, nanos::get);

    private void avanceDe(long secondes) {
        nanos.addAndGet(secondes * 1_000_000_000L);
    }

    private UUID compte(String firebaseUid) {
        UUID id = UUID.randomUUID();
        UserEntity user = mock(UserEntity.class);
        when(user.getId()).thenReturn(id);
        when(userRepository.findByFirebaseUid(firebaseUid)).thenReturn(Optional.of(user));
        return id;
    }

    @Test
    void signal_enregistreLaPresenceAHeureUtc() {
        UUID id = compte("awa");

        presence.recordPresence("awa");

        verify(userRepository).touchLastSeen(id, LocalDateTime.of(2026, 10, 1, 9, 0));
    }

    @Test
    void signalMoinsDe40SecondesApres_neToucheMemePasLaBase() {
        UUID id = compte("awa");

        presence.recordPresence("awa");
        avanceDe(39);
        presence.recordPresence("awa");

        verify(userRepository, times(1)).findByFirebaseUid("awa");
        verify(userRepository, times(1)).touchLastSeen(eq(id), any());
    }

    @Test
    void signalPlusDe40SecondesApres_avanceLaPresence() {
        UUID id = compte("awa");

        presence.recordPresence("awa");
        avanceDe(41);
        presence.recordPresence("awa");

        verify(userRepository, times(2)).touchLastSeen(eq(id), any());
    }

    @Test
    void signal_nEstPasFreineParLOuvertureDeLApp() {
        UUID id = compte("awa");

        presence.onUserSeen(new UserSeenEvent(id));
        presence.recordPresence("awa");

        verify(userRepository, times(2)).touchLastSeen(eq(id), any());
    }

    @Test
    void signalDUnCompteInconnu_neFaitRien() {
        when(userRepository.findByFirebaseUid("visiteur")).thenReturn(Optional.empty());

        presence.recordPresence("visiteur");

        verify(userRepository, never()).touchLastSeen(any(), any());
    }

    @Test
    void signalBaseIndisponible_silencieuxEtRetenteAuSignalSuivant() {
        UUID id = compte("awa");
        when(userRepository.touchLastSeen(eq(id), any()))
                .thenThrow(new IllegalStateException("base indisponible"))
                .thenReturn(1);

        assertThatCode(() -> presence.recordPresence("awa")).doesNotThrowAnyException();
        presence.recordPresence("awa");

        verify(userRepository, times(2)).touchLastSeen(eq(id), any());
    }
}
