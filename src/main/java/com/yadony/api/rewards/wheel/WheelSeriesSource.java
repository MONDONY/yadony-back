package com.yadony.api.rewards.wheel;

import com.yadony.api.rewards.wheel.config.GoldSourceType;
import com.yadony.api.rewards.wheel.config.ObjectiveType;

/**
 * D'où vient une série de chances. {@code COOLDOWN} : la série normale, rouverte après l'attente. Les autres
 * portent le nom de l'objectif ({@link ObjectiveType}) ou de la source en or ({@link GoldSourceType}).
 */
public enum WheelSeriesSource {
    COOLDOWN, ACCOUNT_COMPLETED, PAYMENT_METHOD_ADDED, PARCEL_SENT, TRIP_FIRST_PARCEL, PARCEL_DELIVERED,
    REFEREE_DELIVERED;

    public static WheelSeriesSource of(ObjectiveType type) {
        return valueOf(type.name());
    }

    public static WheelSeriesSource of(GoldSourceType type) {
        return valueOf(type.name());
    }
}
