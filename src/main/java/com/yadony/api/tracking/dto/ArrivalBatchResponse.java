package com.yadony.api.tracking.dto;

/**
 * « Je suis arrivé » : {@code arrived} colis passés ARRIVED par cet appel, {@code alreadyDone} colis du trajet déjà
 * arrivés (rien de créé pour eux), {@code viaStore} vrai si l'arrivée s'est faite au magasin d'arrivée (une étape
 * {@code STORE_ARRIVAL} par colis), faux si elle a suivi {@code mark-arrived}.
 */
public record ArrivalBatchResponse(int arrived, int alreadyDone, boolean viaStore) {
}
