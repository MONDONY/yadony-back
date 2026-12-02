package com.yadony.api.tracking;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.matching.TransportMode;

/**
 * Seul libellé d'une étape du suivi (clés {@code tracking.event.*}), partagé par le suivi dans l'app
 * ({@link TrackingService}), les activités d'un membre ({@code company/MemberActivityQuery}) et les pages publiques
 * ({@link ParcelSteps}, en français).
 *
 * <p>Trajet avec magasin de départ (spec §6) : le DEPART est la réception au magasin (« Au magasin · … »), le TRANSIT
 * la remise au voyageur (« En route »). Bateau : le colis est déposé à l'entrepôt. L'arrivée au magasin (passage 3)
 * porte le nom du magasin d'arrivée, ou le libellé neutre quand il est inconnu.
 */
public final class StepLabels {

    private StepLabels() {
    }

    /** Libellé quand le magasin de départ se reconnaît à son nom ({@code null} : trajet sans magasin de départ). */
    public static String label(TrackingEventType type, TransportMode mode, String departureStoreName,
                               String arrivalStoreName, Messages m) {
        return label(type, mode, departureStoreName != null, departureStoreName, arrivalStoreName, m);
    }

    /**
     * Libellé d'une étape. {@code departureStore} : le trajet a un magasin de départ (règles du magasin) ; son nom
     * {@code departureStoreName} peut manquer, le DEPART reprend alors le libellé d'avant.
     */
    public static String label(TrackingEventType type, TransportMode mode, boolean departureStore,
                               String departureStoreName, String arrivalStoreName, Messages m) {
        return switch (type) {
            case DEPART -> departureStore && departureStoreName != null
                    ? m.get("tracking.event.depart-store", departureStoreName)
                    : m.get(mode == TransportMode.BOAT ? "tracking.event.depart-boat" : "tracking.event.depart");
            case TRANSIT -> m.get(departureStore ? "tracking.event.transit-store" : "tracking.event.transit");
            case ARRIVEE -> m.get("tracking.event.arrivee");
            case STORE_ARRIVAL -> arrivalStoreName != null ? m.get("tracking.event.store-arrival", arrivalStoreName)
                    : m.get("tracking.event.store-arrival-neutral");
        };
    }
}
