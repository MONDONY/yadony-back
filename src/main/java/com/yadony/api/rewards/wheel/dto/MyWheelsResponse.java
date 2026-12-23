package com.yadony.api.rewards.wheel.dto;

import java.time.Instant;
import java.util.List;

/** {@code GET /me/wheels}. Rappel, moments et modal restent éteints tant que leur suivi n'existe pas. */
public record MyWheelsResponse(Instant serverTime, boolean reminderEnabled, long rewardsToUse, boolean modalAllowed,
                               List<Moment> moments, WheelStateResponse normal, WheelStateResponse gold) {

    public record Moment(String moment, String content, int delaySeconds, String frequency) {
    }
}
