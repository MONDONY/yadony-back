package com.yadony.api.travelerstatus;

import com.yadony.api.auth.UserEntity;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.travelerstatus.dto.PublishingEligibilityResponse;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.List;

/**
 * Garde de publication : refuse (403) la publication d'un trajet quand la limite mensuelle de l'utilisateur
 * ou le plafond hebdomadaire de la semaine de départ est atteint (le plus restrictif gagne, voir
 * {@link PublishingEligibilityService}). Partagé par tous les chemins qui créent ou activent un trajet visible
 * des expéditeurs ({@code AnnouncementService}, voyages multi-étapes, le trajet dédié créé par
 * {@code NegotiationService}, les récurrences). Ne s'applique jamais à un brouillon : l'appelant ne le consulte
 * pas. À appeler dans la transaction qui enregistre le trajet : le garde verrouille la ligne de l'utilisateur
 * quand une limite s'applique.
 */
@Component
public class PublishingLimitGate {

    public static final String CODE_STATUS_REQUIRED = "traveler-status-required";
    public static final String CODE_LIMIT_REACHED = "monthly-limit-reached";
    public static final String CODE_GP_PRO_PENDING = "gp-pro-pending";
    public static final String CODE_WEEKLY_LIMIT_REACHED = WeeklyTripCapService.CODE_WEEKLY_LIMIT_REACHED;

    private final PublishingEligibilityService eligibility;
    private final WeeklyTripCapService weeklyCap;

    public PublishingLimitGate(PublishingEligibilityService eligibility, WeeklyTripCapService weeklyCap) {
        this.eligibility = eligibility;
        this.weeklyCap = weeklyCap;
    }

    /**
     * Avant de créer un seul de ces trajets.
     *
     * @param departureDates une date de départ par trajet publié (voyage multi-étapes : une par étape) ; vide pour
     *        un trajet qui garde déjà sa place dans sa semaine (republié) ou dont les dates ne sont pas encore
     *        connues (récurrence) : une publication pour le mois, aucune place dans une semaine
     * @throws YadonyBusinessException 403 {@code traveler-status-required}, {@code monthly-limit-reached},
     *         {@code gp-pro-pending} ou {@code weekly-limit-reached} quand la publication est refusée
     */
    public void assertCanPublish(UserEntity user, List<LocalDate> departureDates) {
        refuseIfNotAllowed(eligibility.evaluateForPublishing(user, departureDates));
    }

    /**
     * Plafond hebdomadaire seul, sans recompter le mois (compté sur la date de publication, qui ne bouge pas) : un
     * trajet déjà publié une fois dont le départ change de semaine y prend une place. Même verrou et même comptage
     * qu'à la publication, dans la transaction de la modification.
     *
     * @throws YadonyBusinessException 403 {@code weekly-limit-reached}
     */
    public void assertWeeklyRoom(UserEntity user, List<LocalDate> departureDates) {
        weeklyCap.firstFullWeek(user, departureDates).ifPresent(week -> {
            throw weeklyRefusal(week.limit(), week.resetsOn());
        });
    }

    private static void refuseIfNotAllowed(PublishingEligibilityResponse e) {
        switch (e.reason()) {
            case OK -> { }
            case STATUS_REQUIRED -> throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, CODE_STATUS_REQUIRED, "problem.traveler-status-required");
            case LIMIT_REACHED -> throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, CODE_LIMIT_REACHED,
                    e.limit() > 1 ? "problem.monthly-trip-limit-reached.other" : "problem.monthly-trip-limit-reached.one",
                    e.limit(), new com.yadony.api.common.i18n.LocalizedDate(e.resetsOn()));
            case GP_PRO_PENDING -> throw YadonyBusinessException.localized(HttpStatus.FORBIDDEN, CODE_GP_PRO_PENDING, "problem.gp-pro-pending");
            case WEEKLY_LIMIT_REACHED -> throw weeklyRefusal(e.weeklyLimit(), e.weeklyResetsOn());
        }
    }

    private static YadonyBusinessException weeklyRefusal(int limit, LocalDate resetsOn) {
        return YadonyBusinessException.localized(HttpStatus.FORBIDDEN, CODE_WEEKLY_LIMIT_REACHED,
                limit > 1 ? "problem.weekly-trip-limit-reached.other" : "problem.weekly-trip-limit-reached.one",
                limit, new com.yadony.api.common.i18n.LocalizedDate(resetsOn));
    }
}
