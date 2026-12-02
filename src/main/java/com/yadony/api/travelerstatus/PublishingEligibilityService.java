package com.yadony.api.travelerstatus;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.auth.UserRepository;
import com.yadony.api.gppro.GpProApplicationRepository;
import com.yadony.api.gppro.GpProApplicationStatus;
import com.yadony.api.matching.AnnouncementRepository;
import com.yadony.api.travelerstatus.dto.PublishingEligibilityResponse;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Décide si un voyageur peut publier un trajet maintenant, d'après la limite mensuelle réglée dans l'admin
 * ({@code users.monthly_trip_limit}).
 *
 * <ul>
 *   <li>GP Pro validé ou limite nulle : toujours {@code OK}, {@code limit = null} (un GP Pro n'est jamais
 *       limité, même si une valeur est saisie).</li>
 *   <li>{@code used < limit} : {@code OK}.</li>
 *   <li>{@code used >= limit} : demande GP Pro ouverte, {@code GP_PRO_PENDING} ; sinon statut jamais
 *       déclaré, {@code STATUS_REQUIRED} ; sinon {@code LIMIT_REACHED}.</li>
 * </ul>
 *
 * <p>Puis, au moment de publier, le plafond hebdomadaire ({@link WeeklyTripCapService}) : {@code WEEKLY_LIMIT_REACHED}
 * quand la semaine d'un départ est pleine. Les deux s'appliquent et le plus restrictif gagne : un refus mensuel vaut
 * quelle que soit la date choisie, un refus hebdomadaire seulement pour cette semaine de départ ; quand les deux
 * bloquent, c'est donc le refus mensuel qui est rendu. Chaque compte garde son référentiel (le mois sur la date de
 * publication, la semaine sur la date de départ).
 */
@Service
public class PublishingEligibilityService {

    /** Demandes ouvertes : en attente de l'identité vérifiée ou de la décision de l'équipe. */
    private static final Set<GpProApplicationStatus> OPEN_APPLICATION =
            EnumSet.of(GpProApplicationStatus.AWAITING_KYC, GpProApplicationStatus.PENDING);

    private final AnnouncementRepository announcementRepository;
    private final GpProApplicationRepository applicationRepository;
    private final UserRepository userRepository;
    private final WeeklyTripCapService weeklyCap;
    private final Clock clock;

    public PublishingEligibilityService(AnnouncementRepository announcementRepository,
                                        GpProApplicationRepository applicationRepository,
                                        UserRepository userRepository,
                                        WeeklyTripCapService weeklyCap,
                                        Clock clock) {
        this.announcementRepository = announcementRepository;
        this.applicationRepository = applicationRepository;
        this.userRepository = userRepository;
        this.weeklyCap = weeklyCap;
        this.clock = clock;
    }

    /**
     * Éligibilité en lecture seule (écran, admin) : ne verrouille rien. Le plafond hebdomadaire n'y refuse jamais
     * (le départ n'est pas encore choisi) : ses champs montrent la semaine en cours.
     */
    @Transactional(readOnly = true)
    public PublishingEligibilityResponse evaluate(UserEntity user) {
        PublishingEligibilityResponse monthly = decide(user, 1);
        return weeklyCap.currentWeek(user).map(week -> withWeek(monthly, monthly.reason(), week)).orElse(monthly);
    }

    /**
     * Éligibilité au moment de publier ces trajets : une date de départ par trajet publié (un voyage multi-étapes :
     * chaque étape compte pour un trajet). La limite mensuelle compte {@code max(1, departureDates.size())}
     * publications ; une liste vide (trajet qui garde déjà sa place dans sa semaine, ou dates encore inconnues
     * d'une récurrence) compte une publication pour le mois et aucune place dans une semaine. Refusé dès que l'un
     * des comptes dépasserait sa limite, pour qu'aucune étape ne soit créée.
     *
     * <p>À appeler DANS la transaction qui enregistre le trajet : quand une limite s'applique (limite mensuelle non
     * nulle hors GP Pro, ou plafond hebdomadaire d'un non-société), la ligne de l'utilisateur est verrouillée AVANT
     * de compter et jusqu'à la validation du trajet, sinon deux publications simultanées passeraient toutes les
     * deux sous la limite. Sans limite applicable, aucun verrou.
     */
    @Transactional
    public PublishingEligibilityResponse evaluateForPublishing(UserEntity user, List<LocalDate> departureDates) {
        UserEntity subject = user;
        if (!user.isGpPro() && user.getMonthlyTripLimit() != null) {
            subject = userRepository.findByIdForUpdate(user.getId()).orElse(user);
        }
        PublishingEligibilityResponse monthly = decide(subject, Math.max(departureDates.size(), 1));
        if (!monthly.allowed()) {
            return monthly;
        }
        return weeklyCap.firstFullWeek(subject, departureDates)
                .map(week -> withWeek(monthly, PublishingEligibilityReason.WEEKLY_LIMIT_REACHED, week))
                .orElse(monthly);
    }

    private static PublishingEligibilityResponse withWeek(PublishingEligibilityResponse monthly,
                                                          PublishingEligibilityReason reason,
                                                          WeeklyTripCapService.WeekUsage week) {
        return new PublishingEligibilityResponse(reason == PublishingEligibilityReason.OK, reason, monthly.limit(),
                monthly.used(), monthly.resetsOn(), monthly.travelerStatus(), week.limit(), week.used(),
                week.resetsOn());
    }

    private PublishingEligibilityResponse decide(UserEntity user, int trips) {
        YearMonth month = currentMonth();
        LocalDate resetsOn = month.plusMonths(1).atDay(1);
        int used = usedThisMonth(user, month);

        boolean unlimited = user.isGpPro() || user.getMonthlyTripLimit() == null;
        if (unlimited) {
            return response(PublishingEligibilityReason.OK, null, used, resetsOn, user);
        }
        int limit = user.getMonthlyTripLimit();
        if (used + trips <= limit) {
            return response(PublishingEligibilityReason.OK, limit, used, resetsOn, user);
        }
        PublishingEligibilityReason reason;
        if (applicationRepository.findFirstByUserIdAndStatusIn(user.getId(), OPEN_APPLICATION).isPresent()) {
            reason = PublishingEligibilityReason.GP_PRO_PENDING;
        } else if (user.getTravelerStatus() == null) {
            reason = PublishingEligibilityReason.STATUS_REQUIRED;
        } else {
            reason = PublishingEligibilityReason.LIMIT_REACHED;
        }
        return response(reason, limit, used, resetsOn, user);
    }

    /** Mois civil en cours, fuseau Europe/Paris (celui de l'alerte « faux particuliers »). */
    private YearMonth currentMonth() {
        return IndividualFrequencyEvaluator.monthOf(LocalDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC));
    }

    /** Trajets publiés (hors brouillons) dans le mois civil, brouillons publiés ce mois-ci compris. */
    public int usedThisMonth(UserEntity user) {
        return usedThisMonth(user, currentMonth());
    }

    private int usedThisMonth(UserEntity user, YearMonth month) {
        // Intervalle semi-ouvert [1er du mois, 1er du mois suivant[, bornes à minuit Europe/Paris converties en
        // UTC (comme announcements.published_at), le même mois civil que l'alerte « faux particuliers ».
        LocalDateTime from = IndividualFrequencyEvaluator.startUtc(month);
        LocalDateTime to = IndividualFrequencyEvaluator.startUtc(month.plusMonths(1));
        long count = announcementRepository.countPublishedInPeriod(user.getId(), from, to);
        return (int) Math.min(count, Integer.MAX_VALUE);
    }

    private static PublishingEligibilityResponse response(PublishingEligibilityReason reason, Integer limit,
                                                          int used, LocalDate resetsOn, UserEntity user) {
        return new PublishingEligibilityResponse(reason == PublishingEligibilityReason.OK, reason, limit, used,
                resetsOn, user.getTravelerStatus());
    }
}
