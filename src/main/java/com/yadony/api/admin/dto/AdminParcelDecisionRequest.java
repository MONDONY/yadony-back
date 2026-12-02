package com.yadony.api.admin.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Corps de {@code POST /admin/disputes/{id}/parcel-decision} : statut du colis décidé par l'admin
 * ({@code HANDED_OVER}, {@code DELIVERED} ou {@code NOT_HANDED_OVER}) et note interne facultative.
 */
public record AdminParcelDecisionRequest(
        @NotNull @Pattern(regexp = "HANDED_OVER|DELIVERED|NOT_HANDED_OVER") String decision,
        @Size(max = 1000) String note
) {
}
