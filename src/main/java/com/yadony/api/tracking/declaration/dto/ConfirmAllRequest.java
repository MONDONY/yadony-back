package com.yadony.api.tracking.declaration.dto;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;

import java.util.List;
import java.util.UUID;

/** Remises à confirmer d'un coup pour un trajet : tout ou rien. */
public record ConfirmAllRequest(@NotEmpty List<@NotNull UUID> declarationIds) {
}
