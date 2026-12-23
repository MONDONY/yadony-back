package com.yadony.api.rewards.wheel;

import com.yadony.api.promo.PromoCodeOrigin;
import com.yadony.api.rewards.ParisMonth;
import com.yadony.api.rewards.RewardBudgetService;
import com.yadony.api.rewards.wheel.config.GoldWheelConfig;
import com.yadony.api.rewards.wheel.config.PrizeConfig;
import com.yadony.api.rewards.wheel.config.PrizeType;
import com.yadony.api.rewards.wheel.config.WheelKind;
import com.yadony.api.rewards.wheel.config.WheelSettings;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Retire les lots en solde que ce compte ne peut plus gagner : plafond mensuel de gains en solde atteint, ou lot plus
 * grand que le reste du budget. Les codes ne sont jamais retirés. Sans lot en solde, aucune lecture en base.
 */
@Component
class BudgetPrizeFilter implements WheelPrizeFilter {

    private final RewardGrantRepository grants;
    private final RewardBudgetService budget;

    BudgetPrizeFilter(RewardGrantRepository grants, RewardBudgetService budget) {
        this.grants = grants;
        this.budget = budget;
    }

    @Override
    public List<PrizeConfig> drawable(UUID userId, WheelKind kind, WheelSettings settings, List<PrizeConfig> prizes,
                                      LocalDateTime now) {
        if (prizes.stream().noneMatch(BudgetPrizeFilter::wallet)) {
            return prizes;
        }
        ParisMonth month = ParisMonth.of(now);
        if (settings instanceof GoldWheelConfig gold && grants.countWalletWins(userId, PromoCodeOrigin.WHEEL_GOLD,
                month.startUtc(), month.endUtc()) >= gold.monthlyWalletWinCap()) {
            return prizes.stream().filter(p -> !wallet(p)).toList();
        }
        Optional<BigDecimal> rest = budget.remaining(month);
        return prizes.stream()
                .filter(p -> !wallet(p) || rest.isEmpty() || p.amount().compareTo(rest.get()) <= 0).toList();
    }

    private static boolean wallet(PrizeConfig prize) {
        return prize.type() == PrizeType.WALLET;
    }
}
