package com.yadony.api.gppro.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/** Décision de l'admin sur un justificatif de société ; un refus exige un motif, que la société lit dans l'app. */
public record CompanyProofDecisionRequest(@NotNull Boolean accept, @Size(max = 1000) String reason) {
}
