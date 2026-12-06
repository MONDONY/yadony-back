package com.yadony.api.externalparcels.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** « Ajouter à mes colis » : le numéro de suivi {@code DON-XXXXXXXX} (casse et tiret libres). */
public record ClaimExternalParcelRequest(@NotBlank @Size(max = 40) String trackingNumber) {}
