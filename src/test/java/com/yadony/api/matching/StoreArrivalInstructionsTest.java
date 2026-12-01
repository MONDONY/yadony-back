package com.yadony.api.matching;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.yadony.api.company.dto.StoreView;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Instructions de retrait par défaut : « {nom}, {adresse}. » seulement. Les horaires du jour ne sont jamais figés dans
 * le texte (revue finale, point 2) : ils sont servis vivants par la vue du magasin d'arrivée ({@code openNow},
 * {@code nextChange}).
 */
class StoreArrivalInstructionsTest {

    private static StoreView store(String hoursJson, String timezone) throws Exception {
        return new StoreView(null, "Abidjan Cocody", "Rue des Jardins", "Abidjan", "CI", BigDecimal.ONE,
                BigDecimal.ONE, timezone, new ObjectMapper().readTree(hoursJson), true, null, null);
    }

    @Test
    void nom_et_adresse_seulement_sans_horaires_du_jour() throws Exception {
        StoreView v = store("{\"monday\":[{\"open\":\"08:00\",\"close\":\"12:00\"},"
                + "{\"open\":\"14:00\",\"close\":\"16:00\"}]}", "Africa/Abidjan");
        assertThat(AnnouncementService.storeArrivalInstructions(v)).isEqualTo("Abidjan Cocody, Rue des Jardins.");
    }

    @Test
    void magasin_ferme_ou_sans_fuseau_meme_texte() throws Exception {
        assertThat(AnnouncementService.storeArrivalInstructions(store("{\"monday\":[]}", "Africa/Abidjan")))
                .isEqualTo("Abidjan Cocody, Rue des Jardins.");
        assertThat(AnnouncementService.storeArrivalInstructions(store("{}", null)))
                .isEqualTo("Abidjan Cocody, Rue des Jardins.")
                .doesNotContain("aujourd'hui").doesNotContain("Fermé").doesNotContain("Ouvert");
    }
}
