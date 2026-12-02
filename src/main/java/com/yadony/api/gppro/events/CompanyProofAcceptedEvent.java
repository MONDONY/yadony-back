package com.yadony.api.gppro.events;

import java.util.UUID;

/**
 * Justificatif de société accepté par l'admin {@code adminId} : le gel {@code COMPANY_PROOF_MISSING} est levé
 * ({@code PayoutHoldEventListener}), la société est prévenue après validation. Rien ne repart seul : les
 * versements déjà retenus attendent l'admin.
 */
public record CompanyProofAcceptedEvent(UUID userId, UUID adminId) {
}
