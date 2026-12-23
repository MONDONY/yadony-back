package com.yadony.api.rewards.wheel;

import java.time.LocalDate;
import java.util.UUID;

/**
 * Ce que la roue sait du compte. {@code adultConfirmed} : majorité déclarée, lue seulement sans date de
 * naissance ; {@code allowed} : compte actif et pays ouvert.
 */
public record WheelPlayer(UUID userId, String firstName, LocalDate birthDate, boolean adultConfirmed, boolean allowed) {
}
