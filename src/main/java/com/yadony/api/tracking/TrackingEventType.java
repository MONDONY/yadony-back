package com.yadony.api.tracking;

public enum TrackingEventType {
    DEPART,
    TRANSIT,
    ARRIVEE,
    /**
     * Passage 3 (spec §6) : colis reçu au magasin d'arrivée, un par colis (index unique V412). Les apps installées ne
     * le connaissent pas : il leur est servi en {@link #legacyName()} {@code TRANSIT}.
     */
    STORE_ARRIVAL;

    /**
     * Valeur du champ historique {@code eventType} lu par les apps déjà installées (point tranché 7) : {@code TRANSIT}
     * pour {@link #STORE_ARRIVAL}, le nom du type sinon. Le vrai type part dans {@code step}.
     */
    public String legacyName() {
        return this == STORE_ARRIVAL ? TRANSIT.name() : name();
    }
}
