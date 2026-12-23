package com.yadony.api.common.rewards;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Tout ce que la roue garde sur une personne, pour l'export RGPD. Dates en UTC.
 *
 * @param adultConfirmedAt   majorité déclarée ; nul si elle ne l'a jamais été
 * @param reminderChosenAt   choix du rappel « roue prête » ; nul = éteint
 * @param laterStreak        « Plus tard » de suite sur les fenêtres de la roue
 * @param displayPausedUntil fin de la pause des fenêtres
 */
public record WheelPersonalData(
        LocalDateTime adultConfirmedAt,
        LocalDateTime reminderChosenAt,
        List<Series> series,
        List<Spin> spins,
        List<Gain> gains,
        List<Reminder> reminders,
        List<Display> displays,
        int laterStreak,
        LocalDateTime displayPausedUntil
) {

    /** @param reference ce qui a donné les chances ; nul quand c'est le colis d'un filleul, donnée d'un autre compte */
    public record Series(UUID id, String wheel, String source, String reference, String audience, int chancesTotal,
                         int chancesLeft, String status, LocalDateTime createdAt, LocalDateTime availableAt,
                         LocalDateTime expiresAt, LocalDateTime suspendedAt, LocalDateTime endedAt) {
    }

    public record Spin(UUID id, UUID seriesId, String wheel, boolean won, LocalDateTime playedAt) {
    }

    /** Code ({@code feePercent}, {@code code}, {@code expiresAt}) ou solde ({@code amount}, {@code currency}). */
    public record Gain(UUID id, UUID spinId, String origin, String type, Integer feePercent, String code,
                       BigDecimal amount, String currency, LocalDateTime obtainedAt, LocalDateTime expiresAt) {
    }

    public record Reminder(UUID seriesId, LocalDateTime sentAt) {
    }

    /** Un compteur par jour de Paris, moment et action. */
    public record Display(LocalDate day, String moment, String action, int times) {
    }
}
