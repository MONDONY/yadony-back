package com.yadony.api.shopping.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.List;

/**
 * Réception de l'achat par le voyageur, chez lui : une à quatre photos, le poids réel, la conformité. Les clés de photos
 * sont celles que {@code POST /storage/upload/tracking} a rendues, sous {@code tracking/{bidId}/} : le service les
 * contrôle avant de les enregistrer. {@code problemReason} (FORBIDDEN_CONTENT, MISSING_OR_DIFFERENT, DAMAGED, OTHER)
 * est obligatoire quand {@code conform} est faux, contrôlé par le service (422
 * {@code shopping-problem-reason-required}). {@code weightKg} tient sur la colonne {@code NUMERIC(6,2)}
 * ({@code @Digits}), sans quoi la base la refuserait en 500 ; chaque clé tient en 512 caractères
 * ({@code tracking_events.photo_url} est un {@code VARCHAR(1024)}). {@code weighed} faux, avec un problème : le voyageur
 * n'a pas pesé, {@code weightKg} est le poids prévu et n'est pas enregistré comme poids réel. Absent (ancienne app) :
 * pesé.
 */
public record ReceptionRequest(
        @NotEmpty @Size(max = 4) List<@NotBlank @Size(max = 512) String> photoKeys,
        @NotNull @DecimalMin("0.1") @Digits(integer = 4, fraction = 2) BigDecimal weightKg,
        @NotNull Boolean conform,
        String problemReason,
        @Size(max = 500) String problemComment,
        Boolean weighed
) {
}
