package com.yadony.api.externalparcels;

/** Étape d'un colis hors Yadony ; la liste est fermée par {@code chk_external_parcels_status} (V421). */
public enum ExternalParcelStatus {
    /** Déposé au magasin de départ, pas encore confié au voyageur. */
    AT_DEPARTURE_STORE,
    /** Remis au voyageur. */
    WITH_TRAVELER,
    /** Arrivé à destination, à remettre au destinataire. */
    ARRIVED,
    /** Remis au destinataire. */
    DELIVERED,
    /** Rendu à l'expéditeur. */
    RETURNED,
    /** Annulé avant le départ. */
    CANCELLED
}
