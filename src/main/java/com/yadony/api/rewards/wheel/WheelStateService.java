package com.yadony.api.rewards.wheel;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.common.commission.CommissionGridService;
import com.yadony.api.common.rewards.WheelReminderPreference;
import com.yadony.api.payments.currency.SupportedCurrency;
import com.yadony.api.rewards.wheel.WheelParcels.Standing;
import com.yadony.api.rewards.wheel.config.ObjectiveConfig;
import com.yadony.api.rewards.wheel.config.PrizeConfig;
import com.yadony.api.rewards.wheel.config.PrizeType;
import com.yadony.api.rewards.wheel.config.WheelAudience;
import com.yadony.api.rewards.wheel.config.WheelConfig;
import com.yadony.api.rewards.wheel.config.WheelConfigService;
import com.yadony.api.rewards.wheel.config.WheelKind;
import com.yadony.api.rewards.wheel.config.WheelOdds;
import com.yadony.api.rewards.wheel.config.WheelSettings;
import com.yadony.api.rewards.wheel.dto.MyWheelsResponse;
import com.yadony.api.rewards.wheel.dto.WheelPrizeResponse;
import com.yadony.api.rewards.wheel.dto.WheelRulesResponse;
import com.yadony.api.rewards.wheel.dto.WheelStateResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/** Ce que l'app affiche : état des deux roues, cases, objectifs, règles. */
@Service
public class WheelStateService {

    /** Les séries d'objectif d'abord, la plus proche d'expirer en tête, puis la série normale. */
    private static final Comparator<WheelSeriesEntity> PLAY_ORDER =
            Comparator.comparing(WheelSeriesEntity::isCooldown).thenComparing(WheelSeriesEntity::getExpiresAt);

    private final WheelConfigService config;
    private final WheelEligibility eligibility;
    private final WheelSeriesService seriesService;
    private final WheelSeriesRepository seriesRepository;
    private final WheelSpinRepository spinRepository;
    private final WheelPrizeFilter prizeFilter;
    private final MyRewardsService rewards;
    private final CommissionGridService commissionGrid;
    private final BigDecimal fallbackMinimumFee;
    private final WheelObjectiveService objectives;
    private final WheelDisplayService displays;
    private final WheelReminderPreference reminder;
    private final WheelClock clock;

    public WheelStateService(WheelConfigService config, WheelEligibility eligibility, WheelSeriesService seriesService,
                             WheelSeriesRepository seriesRepository, WheelSpinRepository spinRepository,
                             WheelPrizeFilter prizeFilter, MyRewardsService rewards,
                             CommissionGridService commissionGrid,
                             @Value("${yadony.commission.minimum-amount:1.00}") BigDecimal fallbackMinimumFee,
                             WheelObjectiveService objectives, WheelDisplayService displays,
                             WheelReminderPreference reminder, WheelClock clock) {
        this.config = config;
        this.eligibility = eligibility;
        this.seriesService = seriesService;
        this.seriesRepository = seriesRepository;
        this.spinRepository = spinRepository;
        this.prizeFilter = prizeFilter;
        this.rewards = rewards;
        this.commissionGrid = commissionGrid;
        this.fallbackMinimumFee = fallbackMinimumFee;
        this.objectives = objectives;
        this.displays = displays;
        this.reminder = reminder;
        this.clock = clock;
    }

    public MyWheelsResponse mine(String firebaseUid) {
        UserEntity user = eligibility.user(firebaseUid);
        WheelPlayer player = eligibility.player(user);
        UUID userId = player.userId();
        LocalDateTime now = clock.now();
        objectives.accountCompleted(user, player, now);
        WheelStateResponse normal = toResponse(userId, read(player, WheelKind.NORMAL, now));
        WheelStateResponse gold = toResponse(userId, read(player, WheelKind.GOLD, now));
        WheelDisplayService.Offer offer = displays.offer(userId, normal, gold, now);
        return new MyWheelsResponse(WheelClock.instant(now), reminder.isWheelReminderEnabled(userId),
                rewards.countToUse(userId, now), rewards.hasAny(userId, now), offer.modalAllowed(), offer.moments(),
                normal, gold);
    }

    /**
     * Lisibles même roue fermée ou en attente ; n'écrit jamais rien. L'état du colis est relu : une série en or perdue
     * est ignorée, et une série en litige ne sert que s'il n'y en a pas d'autre (roue en pause).
     */
    public WheelRulesResponse rules(String firebaseUid, WheelKind kind) {
        UUID userId = eligibility.user(firebaseUid).getId();
        WheelSettings settings = config.wheel(kind);
        LocalDateTime now = clock.now();
        List<WheelSeriesEntity> open = new ArrayList<>();
        List<WheelSeriesEntity> undisputed = new ArrayList<>();
        for (WheelSeriesEntity series : seriesRepository.findOpen(userId, kind)) {
            Standing standing = seriesService.standing(series).orElse(Standing.CLEAR);
            if (standing != Standing.LOST) {
                open.add(series);
            }
            if (standing == Standing.CLEAR) {
                undisputed.add(series);
            }
        }
        List<PrizeConfig> prizes = drawable(userId, kind, settings, open, now);
        WheelAudience audience =
                next(prizes, undisputed, now).or(() -> next(prizes, open, now)).map(WheelSeriesEntity::getAudience).orElse(WheelAudience.ALL);
        WheelOdds odds = WheelOdds.of(prizes, audience);
        List<WheelRulesResponse.Odd> lines = new ArrayList<>();
        odds.prizes().forEach(p -> lines.add(new WheelRulesResponse.Odd(p.type().name(), p.percent(), p.amount(),
                currencyOf(p), p.probabilityBp())));
        lines.add(new WheelRulesResponse.Odd(WheelPrizeResponse.NONE, null, null, null, odds.losingBp()));
        // Validités différentes selon les lots : la plus courte, jamais une promesse trop longue.
        Integer validity = odds.prizes().stream().map(PrizeConfig::validityDays).filter(Objects::nonNull)
                .min(Comparator.naturalOrder()).orElse(null);
        return new WheelRulesResponse(settings.chances(),
                settings instanceof WheelConfig normal ? normal.cooldownMinutes() : null, settings.monthlyWinCap(),
                settings.minAge(), validity, settings.chancesExpiryDays(),
                new WheelRulesResponse.Money(minimumFee(), SupportedCurrency.EUR.name()), lines);
    }

    private WheelView read(WheelPlayer player, WheelKind kind, LocalDateTime now) {
        WheelSettings settings = config.wheel(kind);
        WheelStatus gate = WheelEligibility.gate(player, settings, now);
        return view(player.userId(), kind, settings, gate,
                gate == WheelStatus.READY ? seriesService.read(player.userId(), kind, settings, now) : List.of(), now);
    }

    /** État calculé sur des réglages et des séries déjà lus. Aucune écriture. */
    WheelView view(UUID userId, WheelKind kind, WheelSettings settings, WheelStatus gate,
                   List<WheelSeriesEntity> open, LocalDateTime now) {
        if (gate == WheelStatus.AGE_REQUIRED) {
            return drawn(drawable(userId, kind, settings, List.of(), now), kind, gate, null, now);
        }
        if (gate == WheelStatus.CLOSED) {
            return hidden(kind, WheelStatus.CLOSED, now);
        }
        if (open.isEmpty()) {
            return hidden(kind, WheelStatus.LOCKED, now);
        }
        List<PrizeConfig> prizes = drawable(userId, kind, settings, open, now);
        WheelSeriesEntity series = next(prizes, open, now).orElse(null);
        if (series == null) {
            return hidden(kind, WheelStatus.CLOSED, now);
        }
        WheelStatus status;
        if (monthlyCapReached(userId, kind, settings, now)) {
            status = WheelStatus.MONTHLY_CAP;
        } else if (series.isPlayableAt(now)) {
            status = WheelStatus.READY;
        } else {
            status = series.getStatus() == WheelSeriesStatus.SUSPENDED ? WheelStatus.SUSPENDED : WheelStatus.WAITING;
        }
        return drawn(prizes, kind, status, series, now);
    }

    boolean monthlyCapReached(UUID userId, WheelKind kind, WheelSettings settings, LocalDateTime now) {
        return spinRepository.countWins(userId, kind, WheelClock.parisMonthStart(now, 0),
                WheelClock.parisMonthStart(now, 1)) >= settings.monthlyWinCap();
    }

    private static WheelView hidden(WheelKind kind, WheelStatus status, LocalDateTime now) {
        return new WheelView(kind, status, null, null, now);
    }

    private static WheelView drawn(List<PrizeConfig> prizes, WheelKind kind, WheelStatus status,
                                   WheelSeriesEntity series, LocalDateTime now) {
        WheelOdds odds = WheelOdds.of(prizes, series == null ? WheelAudience.ALL : series.getAudience());
        return odds.hasPrizes() ? new WheelView(kind, status, series, odds, now)
                : hidden(kind, WheelStatus.CLOSED, now);
    }

    /**
     * La série dont on montre l'état et les probabilités : celle qui sera jouée, à défaut la première à venir ou
     * gelée. Seules comptent celles où un lot peut sortir (jamais un tour sans chance de gagner) et non expirées.
     */
    private static Optional<WheelSeriesEntity> next(List<PrizeConfig> prizes, List<WheelSeriesEntity> open,
                                                    LocalDateTime now) {
        return open.stream()
                .filter(s -> !s.isExpiredAt(now) && WheelOdds.of(prizes, s.getAudience()).hasPrizes())
                .min(Comparator.<WheelSeriesEntity>comparingInt(s -> s.isPlayableAt(now) ? 0 : 1)
                        .thenComparing(PLAY_ORDER));
    }

    /** Lots encore gagnables, lus une fois pour toutes les séries : le reste du budget ne se calcule pas par série. */
    private List<PrizeConfig> drawable(UUID userId, WheelKind kind, WheelSettings settings,
                                       List<WheelSeriesEntity> open, LocalDateTime now) {
        return prizeFilter.drawable(userId, kind, settings, concerning(settings, open).toList(), now);
    }

    /** Lots actifs que l'une de ces séries, ou une série pour tous, peut tirer. */
    private static Stream<PrizeConfig> concerning(WheelSettings settings, List<WheelSeriesEntity> open) {
        return settings.prizes().stream().filter(PrizeConfig::enabled).filter(p -> p.audience() == WheelAudience.ALL
                || open.stream().anyMatch(s -> p.appliesTo(s.getAudience())));
    }

    /** Un tour sur ces séries peut donner du solde : le budget doit alors être verrouillé avant {@link #view}. */
    static boolean mayPayWallet(WheelSettings settings, List<WheelSeriesEntity> open) {
        return concerning(settings, open).anyMatch(p -> p.type() == PrizeType.WALLET);
    }

    WheelStateResponse toResponse(UUID userId, WheelView view) {
        WheelSeriesEntity series = view.series();
        WheelStatus status = view.status();
        boolean waiting = status == WheelStatus.WAITING;
        return new WheelStateResponse(status,
                series == null || waiting ? 0 : series.getChancesLeft(),
                series == null ? 0 : series.getChancesTotal(),
                series == null ? null : series.getSource(),
                waiting ? WheelClock.instant(series.getAvailableAt()) : null,
                status == WheelStatus.MONTHLY_CAP
                        ? WheelClock.instant(WheelClock.parisMonthStart(view.now(), 1)) : null,
                view.odds() == null ? List.of() : prizes(WheelSegments.of(view.odds())),
                view.kind() == WheelKind.NORMAL && status != WheelStatus.CLOSED ? objectives(userId) : List.of());
    }

    private List<WheelStateResponse.Objective> objectives(UUID userId) {
        Set<WheelSeriesSource> granted = seriesRepository.findGrantedSources(userId, WheelKind.NORMAL);
        return config.objectives().stream().filter(o -> Boolean.TRUE.equals(o.active()))
                .map(o -> objective(o, granted)).toList();
    }

    private static WheelStateResponse.Objective objective(ObjectiveConfig o, Set<WheelSeriesSource> granted) {
        String repeat = switch (o.type()) {
            case ACCOUNT_COMPLETED, PAYMENT_METHOD_ADDED -> "ONCE";
            case PARCEL_SENT -> "EACH_PARCEL";
            case TRIP_FIRST_PARCEL -> "EACH_TRIP";
        };
        return new WheelStateResponse.Objective(o.type(), o.chances(), repeat,
                "ONCE".equals(repeat) && granted.contains(WheelSeriesSource.of(o.type())));
    }

    static List<WheelPrizeResponse> prizes(List<PrizeConfig> cells) {
        return cells.stream().map(WheelStateService::prize).toList();
    }

    /** Case ou lot pour l'app ; {@code null} : perdu. */
    static WheelPrizeResponse prize(PrizeConfig p) {
        return p == null ? new WheelPrizeResponse(WheelPrizeResponse.NONE, null, null, null)
                : new WheelPrizeResponse(p.type().name(), p.percent(), p.amount(), currencyOf(p));
    }

    private static String currencyOf(PrizeConfig p) {
        return p.type() == PrizeType.WALLET ? SupportedCurrency.EUR.name() : null;
    }

    private BigDecimal minimumFee() {
        return commissionGrid.current().map(g -> g.minimum(SupportedCurrency.EUR)).orElse(fallbackMinimumFee)
                .setScale(2, RoundingMode.HALF_UP);
    }
}
