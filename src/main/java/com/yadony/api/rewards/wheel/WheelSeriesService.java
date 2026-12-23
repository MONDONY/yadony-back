package com.yadony.api.rewards.wheel;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.rewards.wheel.config.WheelAudience;
import com.yadony.api.rewards.wheel.config.WheelConfig;
import com.yadony.api.rewards.wheel.config.WheelConfigService;
import com.yadony.api.rewards.wheel.config.WheelKind;
import com.yadony.api.rewards.wheel.config.WheelSettings;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Vie des séries de chances. Toute création passe sous le verrou de la ligne du compte
 * ({@link UserRepository#lockForUpdate}) : deux lectures ou deux événements simultanés ne créent qu'une série.
 *
 * <p>La roue normale a toujours, dès la première lecture, une seule série {@code COOLDOWN} active : quand elle
 * finit, la suivante est écrite dans la même transaction, ouverte à fin + attente du réglage du moment.
 */
@Service
public class WheelSeriesService {

    /** Référence de la première série normale d'un compte. */
    static final String FIRST = "first";

    private final WheelSeriesRepository repository;
    private final UserRepository userRepository;
    private final WheelConfigService config;
    private final WheelClock clock;
    private final TransactionTemplate transaction;

    public WheelSeriesService(WheelSeriesRepository repository, UserRepository userRepository,
                              WheelConfigService config, WheelClock clock,
                              PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.userRepository = userRepository;
        this.config = config;
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    /**
     * Donne des chances pour un objectif ou une livraison, jouables tout de suite. Idempotent : la même origine
     * rend la série existante, quel que soit son état. Vide si la roue est éteinte ou le compte supprimé.
     */
    @Transactional
    public Optional<WheelSeriesEntity> grant(UUID userId, WheelKind kind, WheelSeriesSource source, String reference,
                                             WheelAudience audience, int chances) {
        requireEarned(source);
        WheelSettings settings = config.wheel(kind);
        if (!Boolean.TRUE.equals(settings.active()) || userRepository.lockForUpdate(userId) == 0) {
            return Optional.empty();
        }
        Optional<WheelSeriesEntity> existing =
                repository.findByUserIdAndWheelAndSourceAndReference(userId, kind, source, reference);
        if (existing.isPresent()) {
            return existing;
        }
        LocalDateTime now = clock.now();
        return Optional.of(repository.save(WheelSeriesEntity.open(userId, kind, source, reference, audience, chances,
                now, now.plusDays(settings.chancesExpiryDays()), now)));
    }

    /** Annule les chances non jouées de cette origine, pour tous les comptes. Rend le nombre de séries annulées. */
    @Transactional
    public int cancelUnplayed(WheelSeriesSource source, String reference) {
        LocalDateTime now = clock.now();
        return change(source, reference, s -> true, s -> s.end(WheelSeriesStatus.CANCELLED, now));
    }

    /** Gèle les chances de cette origine (litige). Une série déjà expirée le reste. */
    @Transactional
    public int suspend(WheelSeriesSource source, String reference) {
        LocalDateTime now = clock.now();
        return change(source, reference, s -> s.getStatus() == WheelSeriesStatus.ACTIVE && !s.isExpiredAt(now),
                s -> s.suspend(now));
    }

    /** Rend les chances gelées ; leur expiration est repoussée de la durée du litige. */
    @Transactional
    public int resume(WheelSeriesSource source, String reference) {
        LocalDateTime now = clock.now();
        return change(source, reference, s -> s.getStatus() == WheelSeriesStatus.SUSPENDED, s -> s.resume(now));
    }

    private int change(WheelSeriesSource source, String reference, Predicate<WheelSeriesEntity> when,
                       Consumer<WheelSeriesEntity> action) {
        requireEarned(source);
        List<WheelSeriesEntity> matching =
                repository.lockOpenByReference(source, reference).stream().filter(when).toList();
        matching.forEach(action);
        return matching.size();
    }

    private static void requireEarned(WheelSeriesSource source) {
        if (source == WheelSeriesSource.COOLDOWN) {
            throw new IllegalArgumentException("La série COOLDOWN n'est gérée que par la roue elle-même");
        }
    }

    /** Séries ouvertes pour l'affichage. Écrit seulement s'il faut créer la première série ou en faire expirer une. */
    List<WheelSeriesEntity> read(UUID userId, WheelKind kind, WheelSettings settings, LocalDateTime now) {
        List<WheelSeriesEntity> open = repository.findOpen(userId, kind);
        boolean stale = open.stream().anyMatch(s -> s.isExpiredAt(now))
                || kind == WheelKind.NORMAL && open.stream().noneMatch(WheelSeriesEntity::isCooldown);
        if (!stale) {
            return open;
        }
        return transaction.execute(status -> {
            userRepository.lockForUpdate(userId);
            return refresh(userId, kind, settings, now);
        });
    }

    /**
     * Séries ouvertes, verrouillées et à jour. À appeler dans une transaction, sous le verrou du compte.
     *
     * @param settings réglages de {@code kind}, lus une seule fois par l'appelant
     */
    List<WheelSeriesEntity> refresh(UUID userId, WheelKind kind, WheelSettings settings, LocalDateTime now) {
        for (WheelSeriesEntity series : repository.lockOpen(userId, kind)) {
            if (series.isExpiredAt(now)) {
                series.end(WheelSeriesStatus.EXPIRED, series.getExpiresAt());
                openNextCooldown(series, settings, now);
            }
        }
        if (kind == WheelKind.NORMAL
                && !repository.existsByUserIdAndWheelAndSource(userId, kind, WheelSeriesSource.COOLDOWN)) {
            openCooldown(userId, FIRST, now, (WheelConfig) settings, now);
        }
        return repository.lockOpen(userId, kind);
    }

    /** Joue une chance ; ouvre l'attente suivante si la série normale vient de finir. */
    void play(WheelSeriesEntity series, boolean won, WheelSettings settings, LocalDateTime now) {
        series.play(won, now);
        openNextCooldown(series, settings, now);
    }

    private void openNextCooldown(WheelSeriesEntity series, WheelSettings settings, LocalDateTime now) {
        if (series.isCooldown() && series.getEndedAt() != null) {
            WheelConfig normal = (WheelConfig) settings;
            openCooldown(series.getUserId(), series.getId().toString(),
                    series.getEndedAt().plusMinutes(normal.cooldownMinutes()), normal, now);
        }
    }

    private void openCooldown(UUID userId, String reference, LocalDateTime availableAt, WheelConfig settings,
                              LocalDateTime now) {
        // L'expiration part de l'ouverture réelle : un compte absent longtemps retrouve des chances entières.
        LocalDateTime usableFrom = availableAt.isAfter(now) ? availableAt : now;
        repository.save(WheelSeriesEntity.open(userId, WheelKind.NORMAL, WheelSeriesSource.COOLDOWN, reference,
                WheelAudience.ALL, settings.chances(), availableAt, usableFrom.plusDays(settings.chancesExpiryDays()),
                now));
    }
}
