package com.yadony.api.shopping.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

/**
 * Trajets à venir du voyageur où un achat resté à quai peut partir, le plus proche d'abord.
 *
 * @param clientWaits le client a choisi d'attendre : sans ce choix, l'ajout est refusé
 * @param trips       vide si le voyageur n'a rien publié vers la même ville
 */
public record ShoppingNextTripsResponse(boolean clientWaits, List<Trip> trips) {

    /**
     * @param remainingKg kilos restants, null au kilo libre
     * @param fits        le colis tient dans la place restante ; faux, l'ajout serait refusé (409 {@code capacity-insufficient})
     */
    public record Trip(UUID announcementId, String departureCity, String arrivalCity, LocalDate departureDate,
                       LocalTime departureTime, LocalDate arrivalDate, BigDecimal remainingKg, boolean fits) {
    }
}
