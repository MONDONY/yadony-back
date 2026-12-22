package com.yadony.api.rewards;

import java.math.BigDecimal;

/**
 * Nouveaux réglages des récompenses, tels que saisis par l'administrateur. {@code feeDiscountEnabled} vaut
 * pour les deux codes : vrai, ce sont des remises sur les frais Yadony (jusqu'à 100 %), faux, des remises
 * en pourcentage du prix (20 % au plus). {@code monthlyBudgetEur} nul = pas de budget.
 */
public record RewardSettingsUpdate(BigDecimal walletAmount, Integer discountPercent, Integer welcomePercent,
                                   Integer codeValidityMonths, Integer maxRewardedReferees,
                                   Boolean feeDiscountEnabled, BigDecimal monthlyBudgetEur,
                                   Integer budgetAlertPercent) {
}
