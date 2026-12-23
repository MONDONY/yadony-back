package com.yadony.api.admin.dto;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * Suivi des roues sur un mois calendaire, heure de Paris. La roue seule : le parrainage est dans
 * {@link RewardStatsResponse}. Chaque nombre est rattaché au mois de son événement, comme là-bas : un code gagné en
 * décembre et utilisé en janvier compte dans {@code codesUsed} de janvier.
 *
 * @param players    comptes ayant joué au moins un tour
 * @param moments    moments affichés au moins une fois, dans l'ordre du réglage
 * @param suspicious paires de comptes à vérifier, les plus actives d'abord
 */
public record WheelStatsResponse(String month, int players, int spins, int wins, int codesIssued, int codesUsed,
                                 BigDecimal walletGrantedEur, BigDecimal waivedFeesEur, List<MomentStats> moments,
                                 List<SuspiciousPair> suspicious) {

    public record MomentStats(String moment, int shown, int played, int later) {
    }

    /** Des identifiants seulement. {@code deliveries} : le plus grand nombre de colis livrés en 30 jours. */
    public record SuspiciousPair(UUID userIdA, UUID userIdB, int deliveries) {
    }
}
