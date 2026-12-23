package com.yadony.api.rewards.wheel;

import com.yadony.api.auth.FirebaseContactService.Contact;
import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.auth.UserStatus;
import com.yadony.api.common.rewards.WheelReadyEvent;
import com.yadony.api.common.rewards.WheelReminderPreference;
import com.yadony.api.rewards.wheel.WheelReminderRepository.Due;
import com.yadony.api.rewards.wheel.config.CountryConfig;
import com.yadony.api.rewards.wheel.config.WheelConfigService;
import com.yadony.api.rewards.wheel.config.WheelKind;
import com.yadony.api.rewards.wheel.config.WheelSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Rappel « roue prête » : au plus un par série, seulement pour qui l'a choisi et peut jouer maintenant.
 *
 * <p><b>Une attente</b> est une série rouverte après un délai (donc jamais la première), dont aucune chance n'est
 * encore jouée. Le plafond du mois en crée une seconde sorte : la roue rouvre le 1er. Un rappel choisi alors que la
 * roue était déjà prête ne vaut que pour l'attente suivante.
 *
 * <p><b>Le rappel du 1er peut manquer</b> : il porte sur la même série que celui de la fin d'attente. Si celui-ci est
 * déjà parti et que le plafond a ensuite été atteint avec d'autres chances (un objectif), ou si une chance de la série
 * a été jouée, rien n'est envoyé le 1er. C'est voulu : mieux vaut un rappel de moins qu'un second pour la même série.
 *
 * <p><b>Une seule fois</b> : la ligne {@code reward_wheel_reminders} est écrite sous le verrou du compte, dans la
 * transaction qui relit la préférence, la série et le droit de jouer ; le push part après le commit
 * ({@link WheelReadyEvent}). Un push en échec est perdu, jamais repris. Une personne qui ne peut pas jouer (pays,
 * âge, plafond, Firebase muet, nuit) ne réserve rien : elle est revue au passage suivant.
 *
 * <p><b>Firebase</b> est lu en dernier et une fois par page : l'indicatif, donc le pays et l'heure, en vient. Les
 * personnes trop jeunes, au plafond ou qui n'attendaient pas sont écartées avant, en base.
 */
@Service
public class WheelReminderService {

    private static final Logger log = LoggerFactory.getLogger(WheelReminderService.class);
    private static final int PAGE_SIZE = 200;
    private static final UUID FIRST = new UUID(0L, 0L);

    private final WheelReminderRepository repository;
    private final WheelConfigService config;
    private final WheelEligibility eligibility;
    private final WheelStateService states;
    private final WheelSeriesRepository seriesRepository;
    private final WheelSpinRepository spinRepository;
    private final UserRepository userRepository;
    private final WheelReminderPreference preference;
    private final ApplicationEventPublisher events;
    private final WheelClock clock;
    private final TransactionTemplate transaction;

    public WheelReminderService(WheelReminderRepository repository, WheelConfigService config, WheelEligibility eligibility,
                                WheelStateService states, WheelSeriesRepository seriesRepository,
                                WheelSpinRepository spinRepository, UserRepository userRepository,
                                WheelReminderPreference preference, ApplicationEventPublisher events,
                                WheelClock clock, PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.config = config;
        this.eligibility = eligibility;
        this.states = states;
        this.seriesRepository = seriesRepository;
        this.spinRepository = spinRepository;
        this.userRepository = userRepository;
        this.preference = preference;
        this.events = events;
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setTimeout(WheelTransactions.TIMEOUT_SECONDS);
    }

    public void setEnabled(String firebaseUid, boolean enabled) {
        preference.setWheelReminder(eligibility.user(firebaseUid).getId(), enabled, clock.now());
    }

    /** Prévient toutes les personnes dont l'attente est finie. Rend le nombre de rappels réservés. */
    public int remindDue() {
        return remindDue(PAGE_SIZE);
    }

    int remindDue(int pageSize) {
        // Hors plage dans tous les pays ouverts (la nuit), ou roue éteinte : aucune lecture.
        if (!Boolean.TRUE.equals(config.wheel(WheelKind.NORMAL).active()) || config.countries().stream()
                .filter(c -> Boolean.TRUE.equals(c.open())).noneMatch(c -> inHours(c.country()))) {
            return 0;
        }
        int sent = 0;
        List<Due> page;
        UUID after = FIRST;
        do {
            LocalDateTime now = clock.now();
            page = repository.findDue(now, WheelClock.parisMonthStart(now, 0), after, Limit.of(pageSize));
            sent += remind(page);
            after = page.isEmpty() ? after : page.get(page.size() - 1).seriesId();
        } while (page.size() == pageSize);
        return sent;
    }

    private int remind(List<Due> page) {
        WheelSettings settings = config.wheel(WheelKind.NORMAL);
        Map<UUID, UserEntity> users = userRepository.findAllById(page.stream().map(Due::userId).toList()).stream()
                .collect(Collectors.toMap(UserEntity::getId, Function.identity()));
        List<Due> waiting = page.stream().filter(due -> users.containsKey(due.userId())
                && safely(due, () -> mayBeReminded(due, users.get(due.userId()), settings))).toList();
        if (waiting.isEmpty()) {
            return 0;
        }
        Map<String, Contact> contacts = eligibility.contacts(
                waiting.stream().map(due -> users.get(due.userId())).toList());
        return (int) waiting.stream().filter(due -> {
            UserEntity user = users.get(due.userId());
            return safely(due, () -> remind(due, user, contacts.get(user.getFirebaseUid()), settings));
        }).count();
    }

    /** Ce que la base suffit à dire. Une personne au plafond le reste jusqu'au 1er : son numéro n'est jamais relu. */
    private boolean mayBeReminded(Due due, UserEntity user, WheelSettings settings) {
        LocalDateTime now = clock.now();
        return WheelEligibility.mayEarn(user, settings, now)
                && !states.monthlyCapReached(due.userId(), WheelKind.NORMAL, settings, now)
                && waitedSince(due, settings, now);
    }

    /** Le pays et l'heure de l'indicatif, puis la réservation. */
    private boolean remind(Due due, UserEntity user, Contact contact, WheelSettings settings) {
        LocalDateTime now = clock.now();
        Optional<String> phone = eligibility.verifiedPhone(user, contact);
        if (phone.flatMap(number -> WheelEligibility.country(number, config.countries())).map(CountryConfig::country)
                .filter(this::inHours).isEmpty()) {
            return false;
        }
        WheelStatus gate = WheelEligibility.gate(eligibility.player(user, phone), settings, now);
        return gate == WheelStatus.READY
                && Boolean.TRUE.equals(transaction.execute(tx -> claim(due, settings, gate, now)));
    }

    /** Une personne en erreur n'arrête pas les autres. */
    private static boolean safely(Due due, BooleanSupplier step) {
        try {
            return step.getAsBoolean();
        } catch (RuntimeException e) {
            log.warn("Rappel « roue prête » en échec, série {}", due.seriesId(), e);
            return false;
        }
    }

    /** La réservation : tout est relu sous le verrou du compte, l'heure et le pays exceptés. */
    private boolean claim(Due due, WheelSettings settings, WheelStatus gate, LocalDateTime now) {
        if (userRepository.lockForUpdate(due.userId()) == 0
                || userRepository.findStatusById(due.userId()).orElse(null) != UserStatus.ACTIVE
                || repository.findDue(now, WheelClock.parisMonthStart(now, 0), due.seriesId()).isEmpty()
                || states.view(due.userId(), WheelKind.NORMAL, settings, gate,
                        seriesRepository.findOpen(due.userId(), WheelKind.NORMAL), now).status() != WheelStatus.READY) {
            return false;
        }
        if (repository.claim(due.seriesId(), due.userId(), now) == 0) {
            return false;
        }
        events.publishEvent(new WheelReadyEvent(due.userId(), due.seriesId()));
        return true;
    }

    /** Le rappel a été choisi avant que la roue ne rouvre : fin de l'attente, ou 1er du mois après un plafond atteint. */
    private boolean waitedSince(Due due, WheelSettings settings, LocalDateTime now) {
        return !due.since().isAfter(due.availableAt()) || spinRepository.countWins(due.userId(), WheelKind.NORMAL,
                WheelClock.parisMonthStart(now, -1), WheelClock.parisMonthStart(now, 0)) >= settings.monthlyWinCap();
    }

    private boolean inHours(String country) {
        return WheelReminderHours.open(country, WheelClock.instant(clock.now()));
    }
}
