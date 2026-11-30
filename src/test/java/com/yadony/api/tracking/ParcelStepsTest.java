package com.yadony.api.tracking;

import com.yadony.api.matching.TransportMode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ParcelStepsTest {

    private static TrackingEventEntity event(TrackingEventType type) {
        TrackingEventEntity e = new TrackingEventEntity();
        e.setEventType(type);
        return e;
    }

    @Test
    void aucunEvenement_attenteDuDepart() {
        assertThat(ParcelSteps.currentStep(List.of(), null)).isEqualTo("En attente du scan de départ");
    }

    @Test
    void depart_seul_enRoute_sansTiretCadratin() {
        String step = ParcelSteps.currentStep(List.of(event(TrackingEventType.DEPART)), null);
        assertThat(step).isEqualTo("Remis au voyageur, en route");
        assertThat(step).doesNotContain("—");
    }

    @Test
    void transit_lEmporteSurDepart() {
        assertThat(ParcelSteps.currentStep(List.of(event(TrackingEventType.DEPART), event(TrackingEventType.TRANSIT)), null))
                .isEqualTo("En transit");
    }

    @Test
    void arrivee_lEmporteSurTout() {
        assertThat(ParcelSteps.currentStep(List.of(event(TrackingEventType.TRANSIT), event(TrackingEventType.ARRIVEE)), null))
                .isEqualTo("Livraison confirmée");
    }

    @Test
    void libelles() {
        assertThat(ParcelSteps.label(TrackingEventType.DEPART, null)).isEqualTo("Colis remis au voyageur");
        assertThat(ParcelSteps.label(TrackingEventType.TRANSIT, null)).isEqualTo("En transit");
        assertThat(ParcelSteps.label(TrackingEventType.ARRIVEE, null)).isEqualTo("Arrivée confirmée");
    }

    @Test
    void bateau_departEstUnDepotALEntrepot() {
        assertThat(ParcelSteps.label(TrackingEventType.DEPART, TransportMode.BOAT)).isEqualTo("Dépôt à l'entrepôt");
        assertThat(ParcelSteps.currentStep(List.of(event(TrackingEventType.DEPART)), TransportMode.BOAT))
                .isEqualTo("Déposé à l'entrepôt");
        // Les étapes suivantes restent communes à tous les modes.
        assertThat(ParcelSteps.label(TrackingEventType.TRANSIT, TransportMode.BOAT)).isEqualTo("En transit");
        assertThat(ParcelSteps.label(TrackingEventType.ARRIVEE, TransportMode.BOAT)).isEqualTo("Arrivée confirmée");
    }

    @Test
    void trajetAvecMagasinDeDepart_auMagasinPuisEnRoute() {
        assertThat(ParcelSteps.label(TrackingEventType.DEPART, TransportMode.PLANE, "Paris 18e"))
                .isEqualTo("Au magasin de Paris 18e");
        assertThat(ParcelSteps.label(TrackingEventType.TRANSIT, TransportMode.PLANE, "Paris 18e"))
                .isEqualTo("En route");
        assertThat(ParcelSteps.label(TrackingEventType.ARRIVEE, TransportMode.PLANE, "Paris 18e"))
                .isEqualTo("Arrivée confirmée");
        assertThat(ParcelSteps.currentStep(List.of(event(TrackingEventType.DEPART)), TransportMode.PLANE, "Paris 18e"))
                .isEqualTo("Au magasin de Paris 18e");
        assertThat(ParcelSteps.currentStep(List.of(event(TrackingEventType.DEPART), event(TrackingEventType.TRANSIT)),
                TransportMode.PLANE, "Paris 18e")).isEqualTo("En route");
        assertThat(ParcelSteps.currentStep(List.of(event(TrackingEventType.ARRIVEE)), TransportMode.PLANE, "Paris 18e"))
                .isEqualTo("Livraison confirmée");
    }

    @Test
    void arriveeAuMagasin_libelleEtEtapeEnCours() {
        assertThat(ParcelSteps.label(TrackingEventType.STORE_ARRIVAL, TransportMode.PLANE, "Paris 18e",
                "Abidjan Cocody")).isEqualTo("Arrivé au magasin de Abidjan Cocody");
        // nom du magasin inconnu (drapeau éteint, magasin introuvable) : libellé neutre
        assertThat(ParcelSteps.label(TrackingEventType.STORE_ARRIVAL, null)).isEqualTo("Arrivé au magasin");
        assertThat(ParcelSteps.label(TrackingEventType.STORE_ARRIVAL, TransportMode.PLANE, null, null))
                .isEqualTo("Arrivé au magasin");
        // les autres étapes gardent leurs libellés
        assertThat(ParcelSteps.label(TrackingEventType.DEPART, TransportMode.PLANE, "Paris 18e", "Abidjan Cocody"))
                .isEqualTo("Au magasin de Paris 18e");
        assertThat(ParcelSteps.label(TrackingEventType.DEPART, TransportMode.PLANE, null, "Abidjan Cocody"))
                .isEqualTo("Colis remis au voyageur");

        List<TrackingEventEntity> received = List.of(event(TrackingEventType.DEPART),
                event(TrackingEventType.TRANSIT), event(TrackingEventType.STORE_ARRIVAL));
        assertThat(ParcelSteps.currentStep(received, TransportMode.PLANE, "Paris 18e", "Abidjan Cocody"))
                .isEqualTo("Arrivé au magasin de Abidjan Cocody");
        assertThat(ParcelSteps.currentStep(List.of(event(TrackingEventType.DEPART),
                event(TrackingEventType.STORE_ARRIVAL)), TransportMode.PLANE, null, "Abidjan Cocody"))
                .isEqualTo("Arrivé au magasin de Abidjan Cocody");
        // la livraison l'emporte
        assertThat(ParcelSteps.currentStep(List.of(event(TrackingEventType.STORE_ARRIVAL),
                event(TrackingEventType.ARRIVEE)), TransportMode.PLANE, "Paris 18e", "Abidjan Cocody"))
                .isEqualTo("Livraison confirmée");
        // sans arrivée au magasin, rien ne change
        assertThat(ParcelSteps.currentStep(List.of(event(TrackingEventType.DEPART)), TransportMode.PLANE,
                "Paris 18e", "Abidjan Cocody")).isEqualTo("Au magasin de Paris 18e");
    }

    @Test
    void sansMagasin_libellesInchanges() {
        for (TransportMode mode : new TransportMode[] {TransportMode.PLANE, TransportMode.BOAT, null}) {
            for (TrackingEventType type : TrackingEventType.values()) {
                assertThat(ParcelSteps.label(type, mode, null)).as("%s %s", type, mode)
                        .isEqualTo(ParcelSteps.label(type, mode));
            }
            assertThat(ParcelSteps.currentStep(List.of(event(TrackingEventType.DEPART)), mode, null))
                    .isEqualTo(ParcelSteps.currentStep(List.of(event(TrackingEventType.DEPART)), mode));
            assertThat(ParcelSteps.currentStep(List.of(event(TrackingEventType.TRANSIT)), mode, null))
                    .isEqualTo("En transit");
        }
    }

    @Test
    void autresModesEtModeInconnu_gardentLesLibellesNeutres() {
        for (TransportMode mode : new TransportMode[] {TransportMode.PLANE, TransportMode.CAR, TransportMode.BUS,
                TransportMode.TRAIN, TransportMode.OTHER, null}) {
            assertThat(ParcelSteps.label(TrackingEventType.DEPART, mode)).as("%s", mode)
                    .isEqualTo("Colis remis au voyageur");
            assertThat(ParcelSteps.currentStep(List.of(event(TrackingEventType.DEPART)), mode)).as("%s", mode)
                    .isEqualTo("Remis au voyageur, en route");
        }
    }
}
