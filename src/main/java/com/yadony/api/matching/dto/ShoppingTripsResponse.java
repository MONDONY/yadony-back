package com.yadony.api.matching.dto;

import java.time.LocalDate;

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
 * @param trips             trajets compatibles, par date de départ puis prix au kilo croissants, sans adresse
 */
public record ShoppingTripsResponse(LocalDate deliveryDate, LocalDate deliveryDateMin, LocalDate deliveryDateMax,
                                    LocalDate earliestDeparture, boolean slowDelivery,
                                    TripSearchPageResponse<AnnouncementSearchResponse> trips) {
}
