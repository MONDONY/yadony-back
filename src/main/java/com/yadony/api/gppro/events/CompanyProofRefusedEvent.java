package com.yadony.api.gppro.events;

import java.util.UUID;

/** Justificatif de société refusé : la société est prévenue après validation et peut en déposer un autre. */
public record CompanyProofRefusedEvent(UUID userId) {
}
