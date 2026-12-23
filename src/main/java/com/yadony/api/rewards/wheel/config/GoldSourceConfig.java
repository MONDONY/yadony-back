package com.yadony.api.rewards.wheel.config;

import java.util.List;

/** Chances de la roue en or données pour un fait donnant droit à une série. Une seule ligne par type. */
public record GoldSourceConfig(GoldSourceType type, Integer chances, Boolean active) {

    static List<GoldSourceConfig> defaults() {
        return List.of(
                new GoldSourceConfig(GoldSourceType.PARCEL_DELIVERED, 3, true),
                new GoldSourceConfig(GoldSourceType.REFEREE_DELIVERED, 3, true));
    }
}
