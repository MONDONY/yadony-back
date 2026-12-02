package com.yadony.api.company.dto;

import java.math.BigDecimal;
import java.util.List;

/**
 * Détail d'un trajet confié au voyageur (spec §8, écran 32) : le trajet, ses colis, le poids total, le magasin où
 * prendre et celui où déposer. Aucun nom de personne, aucun téléphone (ni des personnes ni des magasins), aucun
 * montant. {@code departureStore} / {@code arrivalStore} nuls sans magasin.
 */
public record AssignedTripDetailResponse(AssignedTripResponse trip, PublicStoreView departureStore,
                                         PublicStoreView arrivalStore, int parcelCount, BigDecimal totalWeightKg,
                                         List<Parcel> parcels) {

    /** Un colis du trajet : numéro, contenu, poids, quartier (ou ville) d'arrivée, statut. */
    public record Parcel(String trackingNumber, String content, BigDecimal weightKg, String deliveryArea,
                         String status) {}
}
