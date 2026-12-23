package com.yadony.api.rewards.wheel.dto;

import jakarta.validation.constraints.NotNull;

/** {@code PUT /me/wheels/reminder}. */
public record WheelReminderRequest(@NotNull Boolean enabled) {
}
