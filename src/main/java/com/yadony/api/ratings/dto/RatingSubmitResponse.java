package com.yadony.api.ratings.dto;

import java.util.UUID;

/** Note créée ; {@code published} vaut false tant que l'autre partie n'a pas donné son avis (double aveugle). */
public record RatingSubmitResponse(UUID ratingId, boolean published) {
}
