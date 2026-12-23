package com.yadony.api.rewards.wheel.dto;

import java.time.Instant;
import java.util.UUID;

/** Résultat d'un tour. {@code prize} et {@code reward} absents si perdu ; {@code wheel} : l'état après le tour. */
public record WheelSpinResponse(UUID spinId, int segmentIndex, boolean won, WheelPrizeResponse prize, Reward reward,
                                WheelStateResponse wheel) {

    public record Reward(UUID id, String code, Integer feePercent, Instant expiresAt) {
    }
}
