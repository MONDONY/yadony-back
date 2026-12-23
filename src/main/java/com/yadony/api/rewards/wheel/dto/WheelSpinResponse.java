package com.yadony.api.rewards.wheel.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Résultat d'un tour. {@code segments} : les 10 cases du tirage, que {@code segmentIndex} désigne ({@code
 * wheel.segments} décrit l'état après le tour). {@code prize} et {@code reward} absents si perdu.
 */
public record WheelSpinResponse(UUID spinId, List<WheelPrizeResponse> segments, int segmentIndex, boolean won,
                                WheelPrizeResponse prize, Reward reward, WheelStateResponse wheel) {

    public record Reward(UUID id, String code, Integer feePercent, Instant expiresAt) {
    }
}
