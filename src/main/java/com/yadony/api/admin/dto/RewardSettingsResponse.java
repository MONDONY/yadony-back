package com.yadony.api.admin.dto;

import com.yadony.api.rewards.RewardSettingsEntity;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

/** Réglages des récompenses en vigueur. {@code monthlyBudgetEur} nul = pas de budget ; {@code updatedAt} en UTC. */
public record RewardSettingsResponse(BigDecimal walletAmount, Integer discountPercent, Integer welcomePercent,
                                     Integer codeValidityMonths, Integer maxRewardedReferees,
                                     Boolean feeDiscountEnabled, BigDecimal monthlyBudgetEur,
                                     Integer budgetAlertPercent, LocalDateTime updatedAt, UUID updatedBy) {

    public static RewardSettingsResponse from(RewardSettingsEntity s) {
        return new RewardSettingsResponse(s.getWalletAmount(), s.getDiscountPercent(), s.getWelcomePercent(),
                s.getCodeValidityMonths(), s.getMaxRewardedReferees(), s.getFeeDiscountEnabled(),
                s.getMonthlyBudgetEur(), s.getBudgetAlertPercent(), s.getUpdatedAt(), s.getUpdatedBy());
    }
}
