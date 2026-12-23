package com.yadony.api.matching.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Réponse de {@code GET /announcements/shopping-trips} : la date de livraison retenue chez le voyageur, la fourchette
 * dont elle sort, le premier départ accepté et les trajets compatibles. Tout est calculé côté serveur : l'app n'envoie
 * jamais de date de départ minimale.
 *
 * @param deliveryDate      date de livraison retenue (fin de fourchette par défaut, jamais plus tôt : lot 4)
 * @param deliveryDateMin   début de fourchette, affiché seulement (« min à max jours »)
 * @param deliveryDateMax   fin de fourchette
 * @param earliestDeparture premier départ accepté : {@code deliveryDate} + marge
 *                          ({@code yadony.shopping.min-days-before-departure})
 * @param slowDelivery      une boutique livre lentement : pastille d'affichage seulement
 * @param trips             trajets compatibles, sans adresse : ceux qui reçoivent des achats en ligne d'abord, puis par
 *                          date de départ et prix au kilo croissants
 * @param options           trajets de cette page dont le voyageur a dit « Je reçois des achats en ligne »
 */
public record ShoppingTripsResponse(LocalDate deliveryDate, LocalDate deliveryDateMin, LocalDate deliveryDateMax,
                                    LocalDate earliestDeparture, boolean slowDelivery,
                                    TripSearchPageResponse<AnnouncementSearchResponse> trips,
                                    List<Option> options) {

    /** @param maxKg poids maximum d'une commande ; null sans maximum */
    public record Option(UUID tripId, BigDecimal maxKg) {
    }
}
