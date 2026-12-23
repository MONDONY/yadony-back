package com.yadony.api.rewards.wheel.config;

import java.util.List;

/** Ce que les deux roues ont en commun. */
public interface WheelSettings {
    Boolean active();
    Integer chances();
    Integer monthlyWinCap();
    Integer minAge();
    Integer chancesExpiryDays();
    List<PrizeConfig> prizes();
}
