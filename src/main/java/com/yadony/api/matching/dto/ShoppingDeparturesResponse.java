package com.yadony.api.matching.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * Réponse de {@code GET /announcements/shopping-departures} : qui part vers la ville demandée, et le dernier jour pour
 * commander dans chaque boutique avec ce voyageur.
 *
 * @param departures départs compatibles : ceux qui reçoivent des achats en ligne d'abord, puis par date de départ et
 *                   prix au kilo croissants
 * @param page       numéro de la page, à partir de 0
 * @param hasMore    une page suivante existe
 */
public record ShoppingDeparturesResponse(List<Departure> departures, int page, boolean hasMore) {

    /**
     * @param trip              trajet, sans adresse
     * @param shops             boutiques encore à temps, dans l'ordre de la vitrine ; jamais vide
     * @param lateMerchantCodes boutiques qui livreraient trop tard, dans l'ordre de la vitrine
     * @param shoppingEnabled   le voyageur a dit « Je reçois des achats en ligne »
     * @param shoppingMaxKg     poids maximum d'une commande ; null sans l'option ou sans maximum
     */
    public record Departure(AnnouncementSearchResponse trip, List<Shop> shops, List<String> lateMerchantCodes,
                            boolean shoppingEnabled, BigDecimal shoppingMaxKg) {
    }

    /**
     * @param merchantCode code de la vitrine, {@code other} pour un site hors vitrine
     * @param orderBefore  dernier jour pour commander, ce jour compris (UTC)
     */
    public record Shop(String merchantCode, LocalDate orderBefore) {
    }
}
