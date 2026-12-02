package com.yadony.api.matching.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Une autre date d'une série de trajets récurrents, servie avec la carte de la série dans la
 * recherche. Seulement de quoi choisir une date : l'annonce complète se charge au toucher.
 *
 * @param announcementId annonce de cette date
 * @param departureDate  date de départ
 * @param availableKg    kilos encore disponibles ; null pour un trajet sans capacité en kilos
 * @param status         {@code ACTIVE} (réservable) ou {@code FULL} (complet)
 */
public record SeriesDateResponse(UUID announcementId, LocalDate departureDate, BigDecimal availableKg,
                                 String status) {
}
