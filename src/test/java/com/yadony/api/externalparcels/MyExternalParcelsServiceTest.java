package com.yadony.api.externalparcels;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** Normalisation du numéro de suivi saisi pour « Ajouter à mes colis ». */
class MyExternalParcelsServiceTest {

    @Test
    void normalize_acceptsCaseSpacesAndMissingDash() {
        for (String raw : new String[] {"DON-77B1MN3P", "don-77b1mn3p", " DON77B1MN3P ", "don 77b1mn3p", "Don-77B1 MN3P"}) {
            assertThat(MyExternalParcelsService.normalize(raw)).as(raw).contains("DON-77B1MN3P");
        }
    }

    @Test
    void normalize_rejectsAnythingElse() {
        for (String raw : new String[] {null, "", "  ", "DON-77B1MN3", "DON-77B1MN3PX", "ABC-77B1MN3P", "DON-77B1-MN3P",
                "DON-77B1MN3?", "' OR 1=1 --"}) {
            assertThat(MyExternalParcelsService.normalize(raw)).as(String.valueOf(raw)).isEqualTo(Optional.empty());
        }
    }
}
