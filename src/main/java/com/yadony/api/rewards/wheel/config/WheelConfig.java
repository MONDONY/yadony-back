package com.yadony.api.rewards.wheel.config;

import java.util.List;

/** Roue normale : série de {@code chances} tours, attente de {@code cooldownMinutes} entre deux séries. */
public record WheelConfig(Boolean active, Integer chances, Integer cooldownMinutes, Integer monthlyWinCap,
                          Integer minAge, Integer chancesExpiryDays, List<PrizeConfig> prizes)
        implements WheelSettings {

    /** Éteinte : 3 chances, 300 min, 2 gains par mois, 18 ans, 30 jours ; codes 100/80/50/20 % sur 14 jours. */
    static WheelConfig defaults() {
        return new WheelConfig(false, 3, 300, 2, 18, 30, List.of(
                PrizeConfig.code("normal-100", 100, 14, 200, WheelAudience.ALL),
                PrizeConfig.code("normal-80", 80, 14, 600, WheelAudience.ALL),
                PrizeConfig.code("normal-50", 50, 14, 1200, WheelAudience.ALL),
                PrizeConfig.code("normal-20", 20, 14, 2000, WheelAudience.ALL)));
    }
}
