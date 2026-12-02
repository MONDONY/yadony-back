package com.yadony.api.tracking;

/**
 * Côté du trajet où se fait un geste sur le colis (spec §5) : au départ (passages 1 et 2, DEPART et TRANSIT) ou à
 * l'arrivée (passages 3 et 4, réception au magasin d'arrivée et livraison avec le code, ARRIVEE). Le magasinier n'a de
 * droit que du côté de son magasin.
 */
public enum TrackingSide {
    DEPARTURE,
    ARRIVAL;

    /** Switch exhaustif : un nouveau type d'étape (STORE_ARRIVAL) ne compile pas tant qu'il n'a pas de côté. */
    public static TrackingSide of(TrackingEventType type) {
        if (type == null) {
            return DEPARTURE;
        }
        return switch (type) {
            case DEPART, TRANSIT -> DEPARTURE;
            case ARRIVEE, STORE_ARRIVAL -> ARRIVAL;
        };
    }

    /** Type d'étape envoyé en texte (téléversement d'une photo) ; absent ou inconnu : départ. */
    public static TrackingSide parse(String type) {
        if (type == null || type.isBlank()) {
            return DEPARTURE;
        }
        try {
            return of(TrackingEventType.valueOf(type.trim().toUpperCase(java.util.Locale.ROOT)));
        } catch (IllegalArgumentException e) {
            return DEPARTURE;
        }
    }
}
