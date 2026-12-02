package com.yadony.api.tracking.declaration.dto;

import jakarta.validation.constraints.NotNull;

import java.util.List;
import java.util.UUID;

/**
 * Remises à confirmer d'un coup pour un trajet : tout ou rien. Liste absente ou vide : refusée par le service avec le
 * code métier {@code declaration-list-empty} (pas d'annotation {@code @NotEmpty}, qui rendait l'erreur générique de
 * validation : recette du 01/12, D-8).
 */
public record ConfirmAllRequest(List<@NotNull UUID> declarationIds) {
}
