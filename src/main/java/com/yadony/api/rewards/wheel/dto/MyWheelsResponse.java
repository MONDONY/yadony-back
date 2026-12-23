package com.yadony.api.rewards.wheel.dto;

import java.time.Instant;
import java.util.List;

/**
 * {@code GET /me/wheels}. {@code hasRewards} : au moins un gain dans l'historique, utilisé ou non. Rappel, moments et
 * modal restent éteints tant que leur suivi n'existe pas.
 */
public record MyWheelsResponse(Instant serverTime, boolean reminderEnabled, long rewardsToUse, boolean hasRewards,
                               boolean modalAllowed, List<Moment> moments, WheelStateResponse normal, WheelStateResponse gold) {

    public record Moment(String moment, String content, int delaySeconds, String frequency) {
    }
}
