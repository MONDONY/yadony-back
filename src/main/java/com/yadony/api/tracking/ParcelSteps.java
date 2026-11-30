package com.yadony.api.tracking;

import com.yadony.api.matching.TransportMode;

import java.util.List;

/**
 * Libellés publics des étapes d'un colis, partagés par la page de suivi et la page du QR.
 *
 * <p>Les libellés dépendent du mode du trajet : en bateau, le colis est déposé à l'entrepôt avant la
 * traversée, il n'est pas « remis au voyageur ». Un mode inconnu ({@code null}) reçoit les libellés
 * neutres, jamais ceux d'un mode particulier.
 */
final class ParcelSteps {

    private ParcelSteps() {
    }

    static String label(TrackingEventType type, TransportMode mode) {
        return switch (type) {
            case DEPART -> mode == TransportMode.BOAT ? "Dépôt à l'entrepôt" : "Colis remis au voyageur";
            case TRANSIT -> "En transit";
            case ARRIVEE -> "Arrivée confirmée";
        };
    }

    /**
     * Libellé d'une étape sur un trajet avec magasin de départ (spec §6) : le DEPART est la réception au magasin
     * (« Au magasin de … »), le TRANSIT la remise au voyageur (« En route »). Sans magasin ({@code null}) : libellés
     * inchangés.
     */
    static String label(TrackingEventType type, TransportMode mode, String departureStoreName) {
        if (departureStoreName == null) {
            return label(type, mode);
        }
        return switch (type) {
            case DEPART -> atStore(departureStoreName);
            case TRANSIT -> ON_ITS_WAY;
            case ARRIVEE -> label(type, mode);
        };
    }

    /** Étape en cours, comme {@link #currentStep(List, TransportMode)}, avec les libellés du magasin de départ. */
    static String currentStep(List<TrackingEventEntity> events, TransportMode mode, String departureStoreName) {
        if (departureStoreName == null) {
            return currentStep(events, mode);
        }
        boolean hasArrivee = events.stream().anyMatch(e -> e.getEventType() == TrackingEventType.ARRIVEE);
        boolean hasTransit = events.stream().anyMatch(e -> e.getEventType() == TrackingEventType.TRANSIT);
        boolean hasDepart = events.stream().anyMatch(e -> e.getEventType() == TrackingEventType.DEPART);
        if (hasArrivee || (!hasTransit && !hasDepart)) {
            return currentStep(events, mode);
        }
        return hasTransit ? ON_ITS_WAY : atStore(departureStoreName);
    }

    private static final String ON_ITS_WAY = "En route";

    private static String atStore(String storeName) {
        return "Au magasin de " + storeName;
    }

    static String currentStep(List<TrackingEventEntity> events, TransportMode mode) {
        boolean hasArrivee = events.stream().anyMatch(e -> e.getEventType() == TrackingEventType.ARRIVEE);
        boolean hasTransit = events.stream().anyMatch(e -> e.getEventType() == TrackingEventType.TRANSIT);
        boolean hasDepart = events.stream().anyMatch(e -> e.getEventType() == TrackingEventType.DEPART);
        if (hasArrivee) return "Livraison confirmée";
        if (hasTransit) return "En transit";
        if (hasDepart) {
            return mode == TransportMode.BOAT ? "Déposé à l'entrepôt" : "Remis au voyageur, en route";
        }
        return "En attente du scan de départ";
    }
}
