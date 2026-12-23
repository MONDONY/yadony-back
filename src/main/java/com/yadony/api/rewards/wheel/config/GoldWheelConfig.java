package com.yadony.api.rewards.wheel.config;

import java.util.List;

/** Roue en or : gagnée à la livraison, sans attente ; {@code monthlyWalletWinCap} borne les gains en solde. */
public record GoldWheelConfig(Boolean active, Integer chances, Integer monthlyWinCap, Integer monthlyWalletWinCap,
                              Integer minAge, Integer chancesExpiryDays, List<PrizeConfig> prizes)
        implements WheelSettings {

    /** Éteinte : 3 chances, 4 gains par mois dont 2 en solde ; solde 1/2/5 EUR (voyageur), codes 80/100 % (tous). */
    static GoldWheelConfig defaults() {
        return new GoldWheelConfig(false, 3, 4, 2, 18, 30, List.of(
                PrizeConfig.wallet("gold-1", "1.00", 1500),
                PrizeConfig.wallet("gold-2", "2.00", 800),
                PrizeConfig.wallet("gold-5", "5.00", 200),
                PrizeConfig.code("gold-80", 80, 30, 1500, WheelAudience.ALL),
                PrizeConfig.code("gold-100", 100, 30, 500, WheelAudience.ALL)));
    }
}
