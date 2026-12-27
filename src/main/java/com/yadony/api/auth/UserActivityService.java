package com.yadony.api.auth;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import com.yadony.api.auth.events.UserSeenEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Dernière connexion ({@code users.last_seen_at}), alimentée par deux sources :
 * <ul>
 *   <li>l'ouverture de l'app ({@link #onUserSeen}, FLUTTER-4H) : une écriture au plus par quart
 *       d'heure, l'app relit son profil à chaque reprise ;</li>
 *   <li>le signal de présence ({@link #recordPresence}) : l'app et le site Pro l'envoient toutes les
 *       50 secondes tant qu'ils sont ouverts, pour « En ligne » dans la messagerie.</li>
 * </ul>
 */
@Service
public class UserActivityService {

    private static final Logger log = LoggerFactory.getLogger(UserActivityService.class);
    static final Duration WRITE_INTERVAL = Duration.ofMinutes(15);
    /** Sous les 50 secondes entre deux signaux : un seul appareil écrit à chaque fois, plusieurs non. */
    static final Duration PRESENCE_WRITE_INTERVAL = Duration.ofSeconds(40);
    private static final int MAX_TRACKED_USERS = 50_000;

    private final UserRepository userRepository;
    private final Clock clock;
    private final Cache<UUID, Boolean> recentlyWritten = Caffeine.newBuilder()
            .maximumSize(MAX_TRACKED_USERS)
            .expireAfterWrite(WRITE_INTERVAL)
            .build();
    /** Clé : UID Firebase, pour qu'un signal trop rapproché ne lise même pas l'utilisateur. */
    private final Cache<String, Boolean> recentSignals;

    @org.springframework.beans.factory.annotation.Autowired
    public UserActivityService(UserRepository userRepository) {
        this(userRepository, Clock.systemUTC());
    }

    UserActivityService(UserRepository userRepository, Clock clock) {
        this(userRepository, clock, Ticker.systemTicker());
    }

    UserActivityService(UserRepository userRepository, Clock clock, Ticker ticker) {
        this.userRepository = userRepository;
        this.clock = clock;
        this.recentSignals = Caffeine.newBuilder()
                .maximumSize(MAX_TRACKED_USERS)
                .expireAfterWrite(PRESENCE_WRITE_INTERVAL)
                .ticker(ticker)
                .build();
    }

    /**
     * L'utilisateur a l'app (ou le site Pro) ouverte maintenant. Un compte inconnu est ignoré et un
     * échec reste silencieux : la présence est un confort, elle ne doit jamais gêner l'appelant.
     */
    public void recordPresence(String firebaseUid) {
        if (recentSignals.getIfPresent(firebaseUid) != null) {
            return;
        }
        try {
            userRepository.findByFirebaseUid(firebaseUid)
                    .ifPresent(user -> userRepository.touchLastSeen(user.getId(), LocalDateTime.now(clock)));
            recentSignals.put(firebaseUid, Boolean.TRUE);
        } catch (RuntimeException e) {
            log.warn("Signal de présence non enregistré : {}", e.getMessage());
        }
    }

    /**
     * Un échec n'empêche jamais la connexion. Pas de transaction ici : un rappel dans le
     * quart d'heure ne touche pas la base, et l'écriture ({@link UserRepository#touchLastSeen},
     * REQUIRES_NEW) n'emprunte une connexion qu'au moment d'écrire. Avant, la transaction
     * REQUIRES_NEW s'ouvrait à chaque GET /auth/me, cache plein ou non : une seconde
     * connexion par requête (YADONY-BACK-STAGING-W).
     */
    @EventListener
    public void onUserSeen(UserSeenEvent event) {
        if (recentlyWritten.getIfPresent(event.userId()) != null) {
            return;
        }
        try {
            userRepository.touchLastSeen(event.userId(), LocalDateTime.now(clock));
            recentlyWritten.put(event.userId(), Boolean.TRUE);
        } catch (RuntimeException e) {
            log.warn("Dernière connexion non enregistrée pour {} : {}", event.userId(), e.getMessage());
        }
    }
}
