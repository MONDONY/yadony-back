package com.yadony.api.tracking.declaration.dto;

import jakarta.validation.constraints.NotNull;

/**
 * Déclaration d'une étape du colis.
 *
 * @param action   {@code HANDED_OVER} (l'expéditeur a remis), {@code DELIVERED} (le voyageur a livré) ou
 *                 {@code RECEIVED} (l'expéditeur dit que le colis est arrivé)
 * @param photoKey clé de la photo de la livraison ({@code DELIVERED} seulement), facultative
 */
public record DeclareRequest(@NotNull String action, String photoKey) {
}
