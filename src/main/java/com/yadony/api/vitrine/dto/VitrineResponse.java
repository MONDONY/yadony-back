package com.yadony.api.vitrine.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.yadony.api.vitrine.VitrinePosterRejectReason;

import java.time.LocalDateTime;

/**
 * Vitrine du GP Pro vue par lui-même ({@code GET /me/vitrine}). Les quatre clés sont toujours écrites, à null
 * quand il n'y a rien : l'app distingue « rien » d'une clé absente d'un back plus ancien.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record VitrineResponse(String tagline, LivePoster livePoster, PendingPoster pendingPoster,
                              RejectedPoster rejectedPoster) {

    /** Affiche en ligne, vue de tous. */
    public record LivePoster(String url, double focalY) {
    }

    /** Affiche envoyée, en vérification par l'équipe. */
    public record PendingPoster(String url, double focalY, LocalDateTime submittedAt) {
    }

    /** Dernier refus, montré seulement s'il est plus récent que l'affiche en ligne et sans affiche en attente. */
    public record RejectedPoster(VitrinePosterRejectReason reason, LocalDateTime reviewedAt) {
    }
}
