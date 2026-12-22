package com.yadony.api.admin.dto;

import com.yadony.api.rewards.RewardSettingsUpdate;

import java.math.BigDecimal;

/**
 * Réglages complets des récompenses ({@code PUT /admin/rewards/settings}) : tous les champs sont attendus,
 * {@code monthlyBudgetEur} nul ou absent = pas de budget. Pas d'annotation de validation : les bornes dépendent
 * du type de remise et sont vérifiées par {@code RewardSettingsService}, qui nomme le champ refusé (422).
 */
public record RewardSettingsRequest(BigDecimal walletAmount, Integer discountPercent, Integer welcomePercent,
                                    Integer codeValidityMonths, Integer maxRewardedReferees,
                                    Boolean feeDiscountEnabled, BigDecimal monthlyBudgetEur,
                                    Integer budgetAlertPercent) {

    public RewardSettingsUpdate toUpdate() {
        return new RewardSettingsUpdate(walletAmount, discountPercent, welcomePercent, codeValidityMonths,
                maxRewardedReferees, feeDiscountEnabled, monthlyBudgetEur, budgetAlertPercent);
    }
}
