package com.yadony.api.shopping.dto;

import java.time.LocalDateTime;
import java.util.UUID;

/** Accord enregistré. Aucune adresse ni aucun nom : le voyageur les connaît, l'expéditeur ne les voit pas. */
public record ReceptionConsentResponse(UUID bidId, String state, LocalDateTime consentAt) {
}
