package com.yadony.api.tracking.dto;

import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;

/**
 * Corps facultatif de {@code POST /tracking/announcements/{id}/arrived} (« Je suis arrivé »).
 *
 * @param offlineTimestamp    heure du geste mis en file sans réseau (spec §7), rejetée si elle dépasse l'heure serveur
 *                            de plus de 5 minutes ; gardée sur chaque arrivée au magasin
 * @param arrivalInstructions instructions de retrait, seulement sans magasin d'arrivée (comme {@code mark-arrived}) ;
 *                            avec magasin, ce sont celles du magasin
 */
public record ArrivalBatchRequest(LocalDateTime offlineTimestamp, @Size(max = 1000, message = "{validation.trip.arrival-instructions.max}") String arrivalInstructions) {
}
