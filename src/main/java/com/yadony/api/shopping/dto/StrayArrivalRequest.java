package com.yadony.api.shopping.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * Carton arrivé chez le voyageur alors que le colis achat en ligne est annulé ou refusé : zéro à quatre photos (les clés
 * que {@code POST /storage/upload/tracking} a rendues, sous {@code tracking/{bidId}/} : le service les contrôle avant de
 * les enregistrer, 422 {@code invalid-photo-url}) et un commentaire libre facultatif. Chaque clé tient en 512 caractères.
 */
public record StrayArrivalRequest(
        @Size(max = 4) List<@NotBlank @Size(max = 512) String> photoKeys,
        @Size(max = 500) String comment
) {
}
