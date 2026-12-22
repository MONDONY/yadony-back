package com.yadony.api.common.rewards;

import com.yadony.api.promo.PromoDiscountKind;

import java.math.BigDecimal;

/**
 * Conditions du parrainage en vigueur, lues par {@code referral/} sans connaître l'origine des réglages.
 *
 * @param walletAmount        montant crédité au parrain qui choisit la récompense « solde »
 * @param walletCurrency      devise du solde (toujours « EUR »)
 * @param discountKind        sens de la remise du code personnel du parrain
 * @param discountPercent     remise du code personnel, en pourcent (5 = 5 %)
 * @param welcomeKind         sens de la remise du code de bienvenue du filleul
 * @param welcomePercent      remise du code de bienvenue, en pourcent
 * @param codeValidityMonths  validité des deux codes, en mois
 * @param maxRewardedReferees nombre maximal de filleuls récompensés par parrain
 */
public record ReferralTerms(BigDecimal walletAmount, String walletCurrency,
                            PromoDiscountKind discountKind, int discountPercent,
                            PromoDiscountKind welcomeKind, int welcomePercent,
                            int codeValidityMonths, int maxRewardedReferees) {
}
