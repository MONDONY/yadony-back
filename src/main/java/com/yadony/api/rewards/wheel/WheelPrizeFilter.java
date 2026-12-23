package com.yadony.api.rewards.wheel;

import com.yadony.api.rewards.wheel.config.PrizeConfig;
import com.yadony.api.rewards.wheel.config.WheelKind;
import com.yadony.api.rewards.wheel.config.WheelSettings;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Lots que ce compte peut encore gagner, entre le réglage et {@code WheelOdds} : un lot retiré ici n'est ni
 * dessiné, ni annoncé, ni tiré, et sa probabilité va à « perdu ». Appelé à la lecture (sans transaction) et de
 * nouveau dans la transaction du tour, sous le verrou du compte et, si du solde peut sortir, du budget.
 */
public interface WheelPrizeFilter {

    /** @param prizes lots actifs qui intéressent les séries lues, dans l'ordre du réglage */
    List<PrizeConfig> drawable(UUID userId, WheelKind kind, WheelSettings settings, List<PrizeConfig> prizes,
                               LocalDateTime now);
}
