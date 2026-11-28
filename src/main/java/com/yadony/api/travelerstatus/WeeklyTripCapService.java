package com.yadony.api.travelerstatus;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.common.i18n.LocalizedDate;
import com.yadony.api.company.CompanyPolicy;
import com.yadony.api.matching.AnnouncementRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Plafond hebdomadaire des non-sociétés : au plus {@code yadony.weekly-cap.limit} trajets (3) par semaine, du lundi
 * au dimanche, en comptant les trajets créés ET ceux portés pour une société. La semaine d'un trajet est celle de
 * son jour de départ ({@code departure_date}, date locale du trajet, sans fuseau) ; une étape d'un voyage compte
 * pour un trajet. Une société ({@link CompanyPolicy#isCompany}) n'est jamais plafonnée.
 *
 * <p>Actif seulement si {@code enabled} et qu'aujourd'hui, à Paris, est au plus tôt {@code startsOn} : jamais
 * rétroactif, le contrôle ne tourne qu'au moment de créer, publier ou associer un porteur, et ne touche jamais aux
 * trajets déjà publiés, réservés ou payés.
 */
@Service
public class WeeklyTripCapService {

    public static final String CODE_WEEKLY_LIMIT_REACHED = "weekly-limit-reached";

    /** Fuseau de « aujourd'hui » (activation, semaine en cours), celui de la limite mensuelle. */
    static final ZoneId ZONE = ZoneId.of("Europe/Paris");

    private final AnnouncementRepository announcements;
    private final UserRepository users;
    private final CompanyPolicy companyPolicy;
    private final WeeklyCapProperties properties;
    private final Clock clock;

    public WeeklyTripCapService(AnnouncementRepository announcements, UserRepository users,
                                CompanyPolicy companyPolicy, WeeklyCapProperties properties, Clock clock) {
        this.announcements = announcements;
        this.users = users;
        this.companyPolicy = companyPolicy;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Semaine comptée : la limite, les trajets déjà comptés et le lundi suivant, date à laquelle des départs sont
     * de nouveau libres.
     */
    public record WeekUsage(int limit, int used, LocalDate resetsOn) {
    }

    /** Aujourd'hui à Paris : lundi 00:00 Paris (dimanche 23:00 UTC en hiver) est déjà le lundi. */
    LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), ZONE);
    }

    /** Drapeau allumé et date de début atteinte (à Paris). Sans date de début, jamais actif. */
    public boolean isActive() {
        return properties.enabled() && properties.startsOn() != null && !today().isBefore(properties.startsOn());
    }

    /** Le plafond vaut-il pour cette personne : actif, et elle n'est pas une société. */
    public boolean appliesTo(UserEntity user) {
        return user != null && isActive() && !companyPolicy.isCompany(user);
    }

    /** Trajets créés ou portés par cette personne qui partent dans la semaine (lundi au dimanche) de ce jour. */
    public int usedInWeekOf(UUID userId, LocalDate day) {
        LocalDate monday = mondayOf(day);
        long count = announcements.countCreatedOrCarriedByDepartureDate(userId, monday, monday.plusDays(6));
        return (int) Math.min(count, Integer.MAX_VALUE);
    }

    /**
     * Première semaine que ces départs feraient dépasser (une date par trajet ajouté : une étape = un trajet ; les
     * dates nulles ne prennent aucune place), ou vide quand tout passe ou que le plafond ne s'applique pas. À appeler
     * DANS la transaction qui enregistre le trajet ou le porteur : la ligne de la personne est verrouillée AVANT de
     * compter et jusqu'à la validation, sinon deux créations ou associations simultanées passeraient toutes les deux
     * sous le plafond. Sans date ou sans plafond, aucun verrou.
     */
    @Transactional
    public Optional<WeekUsage> firstFullWeek(UserEntity user, List<LocalDate> departureDates) {
        Map<LocalDate, Long> addedPerWeek = departureDates.stream().filter(Objects::nonNull)
                .map(WeeklyTripCapService::mondayOf)
                .collect(Collectors.groupingBy(Function.identity(), TreeMap::new, Collectors.counting()));
        if (addedPerWeek.isEmpty() || !appliesTo(user)) {
            return Optional.empty();
        }
        users.findByIdForUpdate(user.getId());
        int limit = properties.limit();
        for (Map.Entry<LocalDate, Long> week : addedPerWeek.entrySet()) {
            int used = usedInWeekOf(user.getId(), week.getKey());
            if (used + week.getValue() > limit) {
                return Optional.of(new WeekUsage(limit, used, week.getKey().plusWeeks(1)));
            }
        }
        return Optional.empty();
    }

    /**
     * Le porteur prend ce ou ces trajets (association par une société, publication d'un brouillon qui a déjà un
     * porteur). Verrou et comptage comme {@link #firstFullWeek}.
     *
     * @throws YadonyBusinessException 403 {@code weekly-limit-reached}, message à la société, avec la limite et la
     *         date à laquelle la semaine se libère
     */
    @Transactional
    public void assertCanTake(UserEntity user, List<LocalDate> departureDates) {
        firstFullWeek(user, departureDates).ifPresent(week -> {
            throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, CODE_WEEKLY_LIMIT_REACHED,
                    week.limit() > 1 ? "problem.carrier-weekly-trip-limit-reached.other"
                            : "problem.carrier-weekly-trip-limit-reached.one",
                    week.limit(), new LocalizedDate(week.resetsOn()));
        });
    }

    /** Semaine en cours (à Paris), pour l'écran ; vide quand le plafond ne s'applique pas. Sans verrou. */
    public Optional<WeekUsage> currentWeek(UserEntity user) {
        if (!appliesTo(user)) {
            return Optional.empty();
        }
        LocalDate today = today();
        return Optional.of(new WeekUsage(properties.limit(), usedInWeekOf(user.getId(), today),
                mondayOf(today).plusWeeks(1)));
    }

    /** Même semaine (lundi au dimanche) ? Deux dates nulles ou une seule : faux. */
    public static boolean sameWeek(LocalDate a, LocalDate b) {
        return a != null && b != null && mondayOf(a).equals(mondayOf(b));
    }

    static LocalDate mondayOf(LocalDate day) {
        return day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
    }
}
