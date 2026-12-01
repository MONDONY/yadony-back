package com.yadony.api.tracking.declaration.dto;

import jakarta.validation.constraints.NotNull;

/**
 * Réponse à une déclaration ou à une question.
 *
 * @param action   {@code NOT_YET}, {@code CONFIRM}, {@code DENY}, {@code CONTEST}, {@code WITHDRAW},
 *                 {@code CORRECT_TO_RECEIVED} ou {@code ACKNOWLEDGE}
 * @param photoKey clé de la photo de réception ({@code CONFIRM} et {@code CORRECT_TO_RECEIVED} d'une remise),
 *                 facultative
 */
public record RespondRequest(@NotNull String action, String photoKey) {
}
