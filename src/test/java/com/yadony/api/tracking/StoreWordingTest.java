package com.yadony.api.tracking;

import com.yadony.api.common.i18n.Messages;
import com.yadony.api.common.i18n.TestMessages;
import com.yadony.api.matching.TransportMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Les noms de magasin contiennent déjà « Magasin de … » : aucun libellé ne doit les préfixer une seconde fois par
 * « magasin de » ni produire « de Abidjan » sans élision (revue finale, point 1).
 */
@DisplayName("Libellés des magasins : nom jamais doublé")
class StoreWordingTest {

    private static final String PARIS = "Magasin de Paris 18e";
    private static final String ABIDJAN = "Abidjan Cocody";

    @Test
    void bundles_use_separator_form_in_both_languages() {
        Messages fr = TestMessages.fr();
        Messages en = TestMessages.en();

        assertThat(fr.get("tracking.step.departed-store", PARIS)).isEqualTo("Au magasin · Magasin de Paris 18e");
        assertThat(fr.get("tracking.event.depart-store", PARIS)).isEqualTo("Au magasin · Magasin de Paris 18e");
        assertThat(fr.get("tracking.event.store-arrival", PARIS))
                .isEqualTo("Arrivé au magasin · Magasin de Paris 18e");
        assertThat(en.get("tracking.step.departed-store", PARIS)).isEqualTo("At the store · Magasin de Paris 18e");
        assertThat(en.get("tracking.event.depart-store", PARIS)).isEqualTo("At the store · Magasin de Paris 18e");
        assertThat(en.get("tracking.event.store-arrival", PARIS))
                .isEqualTo("Arrived at the store · Magasin de Paris 18e");
        assertThat(fr.get("problem.wrong-store.detail", PARIS)).isEqualTo("Ce colis doit passer par : Magasin de Paris 18e");
        assertThat(en.get("problem.wrong-store.detail", PARIS))
                .isEqualTo("This parcel must go through: Magasin de Paris 18e");

        List<String> all = new ArrayList<>();
        for (Messages m : List.of(fr, en)) {
            for (String key : List.of("tracking.step.departed-store", "tracking.event.depart-store",
                    "tracking.event.store-arrival", "problem.wrong-store.detail")) {
                all.add(m.get(key, PARIS));
                all.add(m.get(key, ABIDJAN));
            }
            all.add(m.get("store.parcels.notify.message", "YAD-123", PARIS, "Horaires."));
            all.add(m.get("store.parcels.notify.message", "YAD-123", ABIDJAN, "Horaires."));
        }
        assertNoDoubledStore(all);
        assertThat(all).noneMatch(s -> s.contains("—"));
    }

    @Test
    void notify_message_names_store_without_prefix() {
        assertThat(TestMessages.fr().get("store.parcels.notify.message", "YAD-123", PARIS, "Ouvert."))
                .contains("Magasin de Paris 18e").doesNotContain("magasin Magasin");
        assertThat(TestMessages.en().get("store.parcels.notify.message", "YAD-123", PARIS, "Open."))
                .contains("Magasin de Paris 18e").doesNotContain("store Magasin");
    }

    @Test
    void parcel_steps_use_separator_form() {
        assertThat(ParcelSteps.label(TrackingEventType.DEPART, TransportMode.PLANE, PARIS))
                .isEqualTo("Au magasin · Magasin de Paris 18e");
        assertThat(ParcelSteps.label(TrackingEventType.STORE_ARRIVAL, TransportMode.PLANE, PARIS, ABIDJAN))
                .isEqualTo("Arrivé au magasin · Abidjan Cocody");
        assertNoDoubledStore(List.of(
                ParcelSteps.label(TrackingEventType.DEPART, TransportMode.PLANE, PARIS),
                ParcelSteps.label(TrackingEventType.STORE_ARRIVAL, TransportMode.PLANE, PARIS, PARIS),
                ParcelSteps.label(TrackingEventType.STORE_ARRIVAL, TransportMode.PLANE, PARIS, ABIDJAN)));
    }

    private static void assertNoDoubledStore(List<String> texts) {
        assertThat(texts).noneMatch(s -> s.toLowerCase().contains("magasin de magasin"))
                .noneMatch(s -> s.contains("de Abidjan"))
                .noneMatch(s -> s.toLowerCase().contains("magasin magasin"))
                .noneMatch(s -> s.contains("Magasin de Paris 18e store"));
    }
}
