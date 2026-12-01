package com.yadony.api.tracking;

import com.yadony.api.common.i18n.AppLanguage;
import com.yadony.api.common.i18n.MessageSourceFactory;
import com.yadony.api.common.i18n.Messages;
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

    /** Les pages publiques sont en français : mêmes libellés que le suivi ({@link StepLabels}), clés françaises. */
    private static final Messages FR = new Messages(MessageSourceFactory.create(), AppLanguage.FR);

    private ParcelSteps() {
    }

    static String label(TrackingEventType type, TransportMode mode) {
        return label(type, mode, null, null);
    }

    /**
     * Libellé d'une étape sur un trajet avec magasin de départ (spec §6) : le DEPART est la réception au magasin
     * (« Au magasin · … », le nom contient déjà « Magasin de … »), le TRANSIT la remise au voyageur (« En route »).
     * Sans magasin ({@code null}) : libellés inchangés.
     */
    static String label(TrackingEventType type, TransportMode mode, String departureStoreName) {
        return label(type, mode, departureStoreName, null);
    }

    /**
     * Libellé d'une étape avec les deux magasins du trajet (spec §6) : l'arrivée au magasin (STORE_ARRIVAL) donne
     * « Arrivé au magasin · … » ({@code arrivalStoreName}), les autres étapes ceux de {@link #label(TrackingEventType,
     * TransportMode, String)}. Un nom inconnu ({@code null}) donne le libellé neutre.
     */
    static String label(TrackingEventType type, TransportMode mode, String departureStoreName,
                        String arrivalStoreName) {
        return StepLabels.label(type, mode, departureStoreName, arrivalStoreName, FR);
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
        return label(hasTransit ? TrackingEventType.TRANSIT : TrackingEventType.DEPART, mode, departureStoreName);
    }

    /**
     * Étape en cours avec les deux magasins : la livraison l'emporte, puis l'arrivée au magasin, puis les étapes du
     * départ ({@link #currentStep(List, TransportMode, String)}).
     */
    static String currentStep(List<TrackingEventEntity> events, TransportMode mode, String departureStoreName,
                              String arrivalStoreName) {
        boolean hasArrivee = events.stream().anyMatch(e -> e.getEventType() == TrackingEventType.ARRIVEE);
        boolean hasStoreArrival = events.stream().anyMatch(e -> e.getEventType() == TrackingEventType.STORE_ARRIVAL);
        if (!hasArrivee && hasStoreArrival) {
            return label(TrackingEventType.STORE_ARRIVAL, mode, null, arrivalStoreName);
        }
        return currentStep(events, mode, departureStoreName);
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
