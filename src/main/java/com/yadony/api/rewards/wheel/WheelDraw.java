package com.yadony.api.rewards.wheel;

import com.yadony.api.rewards.wheel.config.PrizeConfig;
import com.yadony.api.rewards.wheel.config.WheelOdds;

import java.util.random.RandomGenerator;

/** Le tirage : un entier de 0 à 9 999 comparé aux probabilités cumulées en points de base. */
final class WheelDraw {

    private WheelDraw() {
    }

    /** Le lot tiré, {@code null} si perdu. */
    static PrizeConfig draw(WheelOdds odds, RandomGenerator random) {
        int roll = random.nextInt(WheelOdds.TOTAL_BP);
        int upTo = 0;
        for (PrizeConfig prize : odds.prizes()) {
            upTo += prize.probabilityBp();
            if (roll < upTo) {
                return prize;
            }
        }
        return null;
    }
}
