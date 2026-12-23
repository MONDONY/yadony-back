package com.yadony.api.rewards.wheel.dto;

import jakarta.validation.constraints.NotNull;

import java.util.UUID;

/** {@code idempotencyKey} : tirée par l'app pour un tour, renvoyée telle quelle si elle doit réessayer. */
public record WheelSpinRequest(@NotNull UUID idempotencyKey) {
}
