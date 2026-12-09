package com.yadony.api.vitrine.events;

import com.yadony.api.vitrine.VitrinePosterRejectReason;

import java.util.UUID;

/** Décision de l'équipe sur une affiche de vitrine. {@code reason} est nul pour une affiche validée. */
public record VitrinePosterReviewedEvent(UUID userId, boolean approved, VitrinePosterRejectReason reason) {
}
