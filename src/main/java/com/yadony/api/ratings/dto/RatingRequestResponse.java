package com.yadony.api.ratings.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Un avis à donner : l'autre partie, le trajet, ce qui a été livré et jusqu'à quand. Dates en UTC.
 * Jamais de téléphone ni d'e-mail de l'autre partie.
 */
public record RatingRequestResponse(
        UUID id,
        String raterRole,
        OtherParty otherParty,
        Trip trip,
        int parcelCount,
        BigDecimal totalWeightKg,
        LocalDateTime lastDeliveredAt,
        LocalDateTime expiresAt,
        String photoUrl,
        List<UUID> bidIds
) {

    /** L'autre partie : nom public (prénom + initiale), avatar, badge « Identité ». */
    public record OtherParty(UUID id, String displayName, String avatarUrl, boolean identityVerified) {}

    public record Trip(String departureCity, String arrivalCity, LocalDate departureDate) {}
}
