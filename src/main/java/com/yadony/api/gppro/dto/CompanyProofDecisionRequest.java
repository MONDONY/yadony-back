package com.yadony.api.gppro.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * Décision de l'admin sur un justificatif de société. Un refus exige un motif, conservé pour l'administration
 * ({@code decision_reason}) : il n'est renvoyé ni à l'app ni dans la notification.
 */
public record CompanyProofDecisionRequest(@NotNull Boolean accept, @Size(max = 1000) String reason) {
}
