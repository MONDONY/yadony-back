package com.yadony.api.rewards.wheel;

/** {@code ACTIVE} et {@code SUSPENDED} (litige) sont ouverts ; les autres sont définitifs. */
public enum WheelSeriesStatus {
    ACTIVE, WON, LOST, EXPIRED, CANCELLED, SUSPENDED
}
