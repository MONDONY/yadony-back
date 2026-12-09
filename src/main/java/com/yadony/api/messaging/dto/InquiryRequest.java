package com.yadony.api.messaging.dto;

import java.util.UUID;

/**
 * Ouverture d'une conversation de questions : sur un trajet ({@code announcementId}) OU à un
 * voyageur GP Pro sans trajet ({@code travelerId}). L'un ou l'autre, jamais les deux ni aucun
 * (400 {@code inquiry-target-invalid}, contrôlé par le contrôleur).
 */
public record InquiryRequest(UUID announcementId, UUID travelerId) {

    /** Exactement une cible renseignée. */
    public boolean hasSingleTarget() {
        return (announcementId == null) != (travelerId == null);
    }
}
