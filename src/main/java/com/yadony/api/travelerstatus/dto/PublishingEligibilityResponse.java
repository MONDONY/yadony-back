package com.yadony.api.travelerstatus.dto;

import com.yadony.api.travelerstatus.PublishingEligibilityReason;
import com.yadony.api.travelerstatus.TravelerStatus;

import java.time.LocalDate;

/**
 * Éligibilité du voyageur à publier un trajet maintenant.
 *
 * @param allowed vrai si et seulement si {@code reason} vaut {@code OK}
 * @param limit limite mensuelle de l'utilisateur ; {@code null} quand il n'est jamais limité (aucune limite
 *        saisie, ou GP Pro validé)
 * @param used trajets publiés (hors brouillons) créés dans le mois civil courant
 * @param resetsOn premier jour du mois suivant, quand le compteur repart de zéro
 * @param travelerStatus statut déclaré, {@code null} s'il ne l'a jamais été
 * @param weeklyLimit plafond hebdomadaire (trajets créés ou portés, du lundi au dimanche, par jour de départ) ;
 *        {@code null} quand il ne s'applique pas (plafond éteint ou pas encore commencé, société)
 * @param weeklyUsed trajets comptés dans la semaine : celle en cours (Europe/Paris) pour l'écran, celle du départ
 *        refusé pour {@code WEEKLY_LIMIT_REACHED} ; {@code null} avec {@code weeklyLimit}
 * @param weeklyResetsOn lundi qui suit cette semaine, premier jour de départ de nouveau libre ; {@code null} avec
 *        {@code weeklyLimit}
 */
public record PublishingEligibilityResponse(
        boolean allowed,
        PublishingEligibilityReason reason,
        Integer limit,
        int used,
        LocalDate resetsOn,
        TravelerStatus travelerStatus,
        Integer weeklyLimit,
        Integer weeklyUsed,
        LocalDate weeklyResetsOn
) {

    /** Sans plafond hebdomadaire (champs hebdomadaires nuls), forme d'avant le plafond. */
    public PublishingEligibilityResponse(boolean allowed, PublishingEligibilityReason reason, Integer limit, int used,
                                         LocalDate resetsOn, TravelerStatus travelerStatus) {
        this(allowed, reason, limit, used, resetsOn, travelerStatus, null, null, null);
    }
}
