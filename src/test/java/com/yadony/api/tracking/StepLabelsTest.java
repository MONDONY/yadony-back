package com.yadony.api.tracking;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.matching.TransportMode;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Seul libellé d'étape : mode, magasins de départ et d'arrivée, langue. */
class StepLabelsTest {

    private final Messages fr = TestMessages.fr();
    private final Messages en = TestMessages.en();

    @Test
    void without_store_labels_follow_the_transport_mode() {
        assertThat(StepLabels.label(TrackingEventType.DEPART, TransportMode.PLANE, null, null, fr))
                .isEqualTo("Colis remis au voyageur");
        assertThat(StepLabels.label(TrackingEventType.DEPART, TransportMode.BOAT, null, null, fr))
                .isEqualTo("Dépôt à l'entrepôt");
        assertThat(StepLabels.label(TrackingEventType.TRANSIT, null, null, null, fr)).isEqualTo("En transit");
        assertThat(StepLabels.label(TrackingEventType.ARRIVEE, null, null, null, fr)).isEqualTo("Arrivée confirmée");
        assertThat(StepLabels.label(TrackingEventType.STORE_ARRIVAL, null, null, null, fr))
                .isEqualTo("Arrivé au magasin");
    }

    @Test
    void with_stores_labels_name_the_store() {
        assertThat(StepLabels.label(TrackingEventType.DEPART, TransportMode.BOAT, "Paris 18e", null, fr))
                .isEqualTo("Au magasin · Paris 18e");
        assertThat(StepLabels.label(TrackingEventType.TRANSIT, null, "Paris 18e", null, fr)).isEqualTo("En route");
        assertThat(StepLabels.label(TrackingEventType.STORE_ARRIVAL, null, "Paris 18e", "Abidjan Cocody", en))
                .isEqualTo("Arrived at the store · Abidjan Cocody");
    }

    @Test
    void departure_store_without_known_name_keeps_the_old_depart_label_but_the_store_transit() {
        assertThat(StepLabels.label(TrackingEventType.DEPART, TransportMode.PLANE, true, null, null, fr))
                .isEqualTo("Colis remis au voyageur");
        assertThat(StepLabels.label(TrackingEventType.TRANSIT, TransportMode.PLANE, true, null, null, fr))
                .isEqualTo("En route");
    }
}
