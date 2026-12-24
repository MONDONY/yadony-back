package com.yadony.api.shopping.dto;

import jakarta.validation.constraints.NotNull;

import java.util.UUID;

/** Trajet à venir du voyageur où emporter un achat resté à quai. */
public record ShoppingNextTripRequest(@NotNull UUID announcementId) {
}
