package com.yadony.api.matching.events;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Un fil déjà payé a été matérialisé sur un trajet au kilo qui n'avait plus assez de place : le colis n'a pris que les
 * kilos restants ({@code takenKg} sur {@code weightKg}). Pendant au kilo de {@link TripVolumeOverbookedEvent}. Publié par
 * {@code ThreadAcceptedBidListener} ; l'équipe est alertée (aucun argent ne bouge ici).
 */
public record TripWeightOverbookedEvent(UUID announcementId, UUID bidId, BigDecimal weightKg, BigDecimal takenKg) {}
