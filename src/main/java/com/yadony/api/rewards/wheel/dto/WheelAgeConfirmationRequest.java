package com.yadony.api.rewards.wheel.dto;

import jakarta.validation.constraints.NotNull;

/** {@code adult} : la personne déclare avoir 18 ans ou plus. */
public record WheelAgeConfirmationRequest(@NotNull Boolean adult) {
}
