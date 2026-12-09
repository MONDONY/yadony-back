package com.yadony.api.matching.dto;

import java.math.BigDecimal;
import java.util.List;

/**
 * Prix par article d'un GP Pro, tels qu'un expéditeur les lit sur son profil.
 *
 * <p>Jamais le net du voyageur : seulement le prix affiché ({@code PriceGridService#displayPrice}),
 * dans la devise active du voyageur. {@code priceBeforeServiceFee} dit si ce prix s'entend hors frais
 * de service (grille de commission en vigueur), l'app l'indique alors à côté.
 */
public record PublicPriceGridResponse(String currency, boolean priceBeforeServiceFee, List<Item> items) {

    public PublicPriceGridResponse {
        items = items == null ? List.of() : List.copyOf(items);
    }

    public record Item(String label, BigDecimal unitPriceDisplay) {
    }
}
