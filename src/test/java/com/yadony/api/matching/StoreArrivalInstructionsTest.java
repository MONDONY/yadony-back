package com.yadony.api.matching;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.company.dto.StoreView;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class StoreArrivalInstructionsTest {

    private static StoreView store(String hoursJson, String timezone) throws Exception {
        return new StoreView(null, "Abidjan Cocody", "Rue des Jardins", "Abidjan", "CI", BigDecimal.ONE,
                BigDecimal.ONE, timezone, new ObjectMapper().readTree(hoursJson), true, null, null);
    }

    @Test
    void plusieurs_plages_du_jour_du_magasin() throws Exception {
        // lundi 30 novembre 2026, 10:00 UTC = lundi à Abidjan
        StoreView v = store("{\"monday\":[{\"open\":\"08:00\",\"close\":\"12:00\"},"
                + "{\"open\":\"14:00\",\"close\":\"16:00\"},{\"open\":\"17:00\",\"close\":\"19:00\"}]}",
                "Africa/Abidjan");
        assertThat(StoreArrivalInstructions.of(v, Instant.parse("2026-11-30T10:00:00Z"))).isEqualTo(
                "Abidjan Cocody, Rue des Jardins. Ouvert aujourd'hui de 08:00 à 12:00, de 14:00 à 16:00 et de"
                        + " 17:00 à 19:00.");
    }

    @Test
    void le_jour_est_celui_du_fuseau_du_magasin_pas_utc() throws Exception {
        // dimanche 29 novembre 2026, 23:30 UTC = lundi 00:30 à Paris
        StoreView v = store("{\"monday\":[{\"open\":\"09:00\",\"close\":\"18:00\"}]}", "Europe/Paris");
        assertThat(StoreArrivalInstructions.of(v, Instant.parse("2026-11-29T23:30:00Z")))
                .endsWith("Ouvert aujourd'hui de 09:00 à 18:00.");
    }

    @Test
    void jour_sans_plage_ferme() throws Exception {
        StoreView v = store("{\"monday\":[]}", "Africa/Abidjan");
        assertThat(StoreArrivalInstructions.of(v, Instant.parse("2026-11-30T10:00:00Z")))
                .isEqualTo("Abidjan Cocody, Rue des Jardins. Fermé aujourd'hui.");
    }
}
