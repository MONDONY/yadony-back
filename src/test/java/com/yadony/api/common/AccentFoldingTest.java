package com.yadony.api.common;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Les deux listes de {@link AccentFolding} se lisent position à position dans {@code translate()} : même longueur,
 * et chaque lettre accentuée tombe sur sa lettre de base. Une lettre en trop décalait la fin de la table (« ç »
 * devenait « u », « ñ » « c », « ý » « n »).
 */
class AccentFoldingTest {

    @Test
    void both_lists_have_the_same_length() {
        assertThat(AccentFolding.UNACCENTED).hasSameSizeAs(AccentFolding.ACCENTED);
    }

    @Test
    void each_accented_letter_maps_to_its_base_letter() {
        String expected = java.text.Normalizer.normalize(AccentFolding.ACCENTED, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "");
        assertThat(AccentFolding.UNACCENTED).isEqualTo(expected);
    }
}
