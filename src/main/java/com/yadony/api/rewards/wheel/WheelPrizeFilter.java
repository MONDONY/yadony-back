package com.yadony.api.rewards.wheel;

import com.yadony.api.rewards.wheel.config.PrizeConfig;
import com.yadony.api.rewards.wheel.config.WheelKind;

import java.util.List;
import java.util.UUID;

/**
 * Lots que ce compte peut encore gagner, entre le réglage et {@code WheelOdds} : un lot retiré ici n'est ni
 * dessiné, ni annoncé, ni tiré, et sa probabilité va à « perdu ». Appelé à la lecture (sans transaction) et de
 * nouveau dans la transaction du tour, sous le verrou du compte.
 */
public interface WheelPrizeFilter {

    List<PrizeConfig> drawable(UUID userId, WheelKind kind, List<PrizeConfig> prizes);
}
