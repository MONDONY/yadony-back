package com.yadony.api.rewards.wheel;

import com.yadony.api.auth.UserRepository;
import com.yadony.api.rewards.wheel.WheelParcels.Standing;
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
import java.util.Collection;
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
    private final WheelParcels parcels;
    private final WheelClock clock;
    private final TransactionTemplate transaction;

    public WheelSeriesService(WheelSeriesRepository repository, UserRepository userRepository,
                              WheelConfigService config, WheelParcels parcels, WheelClock clock,
                              PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.userRepository = userRepository;
        this.config = config;
        this.parcels = parcels;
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

    /** Annule les chances non jouées de ces origines, pour tous les comptes. Rend le nombre de séries annulées. */
    @Transactional
    public int cancelUnplayed(Collection<WheelSeriesSource> sources, String reference) {
        LocalDateTime now = clock.now();
        return change(sources, reference, s -> true, s -> s.end(WheelSeriesStatus.CANCELLED, now));
    }

    /** Gèle les chances de ces origines (litige). Une série déjà expirée le reste. */
    @Transactional
    public int suspend(Collection<WheelSeriesSource> sources, String reference) {
        LocalDateTime now = clock.now();
        return change(sources, reference, s -> s.getStatus() == WheelSeriesStatus.ACTIVE && !s.isExpiredAt(now),
                s -> s.suspend(now));
    }

    /** Rend les chances gelées ; leur expiration est repoussée de la durée du litige. */
    @Transactional
    public int resume(Collection<WheelSeriesSource> sources, String reference) {
        LocalDateTime now = clock.now();
        return change(sources, reference, s -> s.getStatus() == WheelSeriesStatus.SUSPENDED, s -> s.resume(now));
    }

    /**
     * Aligne les séries ouvertes d'un colis livré sur son état : gelées pendant un litige, rendues ensuite, annulées
     * si la livraison est perdue. L'état est relu APRÈS le verrou des séries : un litige enregistré plus tard annonce
     * son ouverture plus tard, et cette annonce attend ce verrou.
     *
     * @return l'état du colis, vide s'il n'existe pas
     */
    @Transactional
    public Optional<Standing> align(Collection<WheelSeriesSource> sources, UUID bidId) {
        LocalDateTime now = clock.now();
        List<WheelSeriesEntity> open = repository.lockOpenByReference(sources, bidId.toString());
        Optional<Standing> standing = parcels.standing(bidId);
        standing.ifPresent(state -> open.forEach(s -> align(s, state, now)));
        return standing;
    }

    private static void align(WheelSeriesEntity series, Standing standing, LocalDateTime now) {
        if (!misaligned(series, standing, now)) {
            return;
        }
        switch (standing) {
            case LOST -> series.end(WheelSeriesStatus.CANCELLED, now);
            case DISPUTED -> series.suspend(now);
            case CLEAR -> series.resume(now);
        }
    }

    /** Une série ouverte dont l'état ne suit pas celui du colis. Une série déjà expirée le reste. */
    private static boolean misaligned(WheelSeriesEntity series, Standing standing, LocalDateTime now) {
        return switch (standing) {
            case LOST -> !series.isExpiredAt(now);
            case DISPUTED -> series.getStatus() == WheelSeriesStatus.ACTIVE && !series.isExpiredAt(now);
            case CLEAR -> series.getStatus() == WheelSeriesStatus.SUSPENDED;
        };
    }

    /** État du colis dont vient une série en or ; vide pour la roue normale. */
    private Optional<Standing> standing(WheelSeriesEntity series) {
        if (series.getWheel() != WheelKind.GOLD) {
            return Optional.empty();
        }
        try {
            return parcels.standing(UUID.fromString(series.getReference()));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private int change(Collection<WheelSeriesSource> sources, String reference, Predicate<WheelSeriesEntity> when,
                       Consumer<WheelSeriesEntity> action) {
        sources.forEach(WheelSeriesService::requireEarned);
        List<WheelSeriesEntity> matching =
                repository.lockOpenByReference(sources, reference).stream().filter(when).toList();
        matching.forEach(action);
        return matching.size();
    }

    private static void requireEarned(WheelSeriesSource source) {
        if (source == WheelSeriesSource.COOLDOWN) {
            throw new IllegalArgumentException("La série COOLDOWN n'est gérée que par la roue elle-même");
        }
    }

    /** Séries ouvertes pour l'affichage. Écrit seulement s'il faut créer, faire expirer ou réaligner une série. */
    List<WheelSeriesEntity> read(UUID userId, WheelKind kind, WheelSettings settings, LocalDateTime now) {
        List<WheelSeriesEntity> open = repository.findOpen(userId, kind);
        boolean stale = open.stream().anyMatch(s -> s.isExpiredAt(now))
                || kind == WheelKind.NORMAL && open.stream().noneMatch(WheelSeriesEntity::isCooldown)
                || open.stream().anyMatch(s -> standing(s).filter(state -> misaligned(s, state, now)).isPresent());
        if (!stale) {
            return open;
        }
        return transaction.execute(status -> {
            userRepository.lockForUpdate(userId);
            return refresh(userId, kind, settings, now);
        });
    }

    /**
     * Séries ouvertes, verrouillées et à jour. C'est ici, dans la transaction du tour, qu'aucun tour en or ne passe
     * pendant un litige ouvert et qu'aucune série ne reste gelée pour toujours, même si un événement a manqué. À
     * appeler dans une transaction, sous le verrou du compte.
     *
     * @param settings réglages de {@code kind}, lus une seule fois par l'appelant
     */
    List<WheelSeriesEntity> refresh(UUID userId, WheelKind kind, WheelSettings settings, LocalDateTime now) {
        for (WheelSeriesEntity series : repository.lockOpen(userId, kind)) {
            standing(series).ifPresent(state -> align(series, state, now));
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
