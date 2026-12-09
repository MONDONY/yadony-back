package com.yadony.api.vitrine.dto;

import java.time.LocalDateTime;
import java.util.UUID;

/** Ligne de la file « Affiches à vérifier ». {@code liveImageUrl} : affiche en ligne du même GP Pro, null sinon. */
public record AdminVitrinePosterRow(UUID id, UUID userId, String displayName, String businessName, String imageUrl,
                                    double focalY, LocalDateTime submittedAt, String liveImageUrl) {
}
