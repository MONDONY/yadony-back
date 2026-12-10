package com.yadony.api.ratings.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/** Avis donné sur une demande : étoiles, cases cochées (codes de {@code RatingTag}) et commentaire facultatif. */
public record RatingRequestSubmitRequest(
        @Min(1) @Max(5) int stars,
        @NotNull @Size(max = 6) List<String> tags,
        @Size(max = 200) String comment) {
}
