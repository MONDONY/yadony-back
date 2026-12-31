package com.yadony.api.admin.userview.dto;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Synthèse d'un utilisateur pour la fiche admin. Tout champ interdit à l'appelant ou pas encore
 * calculé vaut {@code null} (jamais 0) : 0 signifie « calculé, aucun ».
 */
public record AdminUserOverviewResponse(
        Kpis kpis,
        List<InProgressItem> inProgress,
        List<TimelineEntry> timeline
) {

    public record Kpis(
            Integer parcelsInProgress,
            Integer activeTrips,
            /** Montant BRUT des paiements retenus (commission incluse), comme le filtre « retenus » de la liste des transactions. */
            List<MoneyAmount> heldByCurrency,
            /** Soldes du portefeuille, un par compte ouvert, jamais additionnés ; liste vide = aucun compte. */
            List<MoneyAmount> walletBalances,
            Integer openDisputes,
            Integer totalDisputes,
            Integer reportsReceived,
            Integer reportsSent,
            Integer reportsPending,
            Double averageRating,
            Integer ratingCount
    ) {}

    /** {@code amountCents} est en centièmes (montant x 100) pour toutes les devises, XOF compris, comme les autres DTO admin. */
    public record MoneyAmount(String currency, long amountCents) {}

    /** {@code kind} vaut {@code PARCEL} ou {@code TRIP}. */
    public record InProgressItem(
            String kind,
            UUID id,
            String reference,
            String corridor,
            String role,
            String status,
            Instant updatedAt,
            MoneyAmount amount
    ) {}

    public record TimelineEntry(
            String kind,
            String title,
            String detail,
            Instant at,
            String refType,
            UUID refId
    ) {}
}
