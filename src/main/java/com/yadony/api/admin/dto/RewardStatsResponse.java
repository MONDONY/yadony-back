package com.yadony.api.admin.dto;

import java.math.BigDecimal;

/**
 * Suivi des récompenses sur un mois calendaire, heure de Paris. Chaque nombre est rattaché au
 * mois de son événement : crédit, utilisation du code, création du code, inscription, premier envoi livré.
 * Les montants comptent le parrainage et la roue ; les nombres de codes et de filleuls, le parrainage seul.
 *
 * @param month            mois au format {@code 2027-01}
 * @param budgetEur        budget mensuel réglé aujourd'hui, nul sans budget
 * @param spentEur         {@code walletGrantedEur + waivedFeesEur}
 * @param walletGrantedEur soldes offerts, à leur valeur faciale
 * @param waivedFeesEur    frais Yadony abandonnés par les codes utilisés et non rendus
 */
public record RewardStatsResponse(String month, BigDecimal budgetEur, BigDecimal spentEur,
                                  BigDecimal walletGrantedEur, BigDecimal waivedFeesEur, int codesIssued,
                                  int codesUsed, int refereesSignedUp, int refereesDelivered) {
}
