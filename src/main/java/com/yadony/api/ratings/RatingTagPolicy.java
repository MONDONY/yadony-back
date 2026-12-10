package com.yadony.api.ratings;

import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Règles des cases d'un avis : chaque code appartient au catalogue du rôle, sans doublon ; au moins une case
 * négative à 1 ou 2 étoiles ; aucune case négative à 4 ou 5 étoiles. À 3 étoiles, tout mélange est permis.
 */
@Component
public class RatingTagPolicy {

    public void validate(RatingRaterRole role, int stars, List<String> tags) {
        List<String> codes = tags == null ? List.of() : tags;
        Set<String> seen = new HashSet<>();
        boolean hasNegative = false;
        for (String code : codes) {
            RatingTag tag = RatingTag.lookup(role, code)
                    .orElseThrow(() -> new InvalidRatingTagsException("problem.rating.tags-unknown"));
            if (!seen.add(code)) {
                throw new InvalidRatingTagsException("problem.rating.tags-duplicate");
            }
            hasNegative |= tag.isNegative();
        }
        if (stars <= 2 && !hasNegative) {
            throw new InvalidRatingTagsException("problem.rating.tags-negative-required");
        }
        if (stars >= 4 && hasNegative) {
            throw new InvalidRatingTagsException("problem.rating.tags-negative-forbidden");
        }
    }
}
