package com.yadony.api.vitrine;

import com.yadony.api.common.YadonyBusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TaglinePolicyTest {

    @Test
    void nullOrBlankClearsTheTagline() {
        assertThat(TaglinePolicy.normalize(null)).isNull();
        assertThat(TaglinePolicy.normalize("")).isNull();
        assertThat(TaglinePolicy.normalize("   ")).isNull();
    }

    @Test
    void keepsAValidSentence_trimmed() {
        assertThat(TaglinePolicy.normalize("  Paris → Dakar chaque semaine  "))
                .isEqualTo("Paris → Dakar chaque semaine");
    }

    @Test
    void acceptsExactlyFortyCharacters_afterTrim() {
        String forty = "a".repeat(40);
        assertThat(TaglinePolicy.normalize("  " + forty + "  ")).isEqualTo(forty);
    }

    @Test
    void refusesMoreThanFortyCharacters() {
        assertThatThrownBy(() -> TaglinePolicy.normalize("a".repeat(41)))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(e.getErrorCode()).isEqualTo("vitrine-tagline-too-long");
                });
    }

    @Test
    void keepsShortNumbers_likeKilosOrYears() {
        assertThat(TaglinePolicy.normalize("23 kg dès 2026, 5 départs")).isNotNull();
        assertThat(TaglinePolicy.normalize("Depuis 12345 colis")).isNotNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Appelez le 771234567",
            "WhatsApp 77 123 45 67",
            "Tél 06.12.34.56.78",
            "+221-77-123-45-67",
            "06/12/34/56/78",
            "(06) 12 34 56 78",
            "Contact ０６１２３４５６７８",
            "Voir http://yadony.com",
            "HTTPS colis",
            "www.mon-gp.fr",
            "Écrivez à gp@gmail",
            "Mon site gpdakar.com",
            "Infos sur gp-express.SN",
    })
    void refusesNumbersAndLinks(String tagline) {
        assertThatThrownBy(() -> TaglinePolicy.normalize(tagline))
                .isInstanceOfSatisfying(YadonyBusinessException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
                    assertThat(e.getErrorCode()).isEqualTo("vitrine-tagline-contact");
                });
    }

    @Test
    void anEndOfSentenceDotIsNotADomain() {
        assertThat(TaglinePolicy.normalize("Rapide. Fiable. Ponctuel.")).isNotNull();
        assertThat(TaglinePolicy.normalize("Paris.Dakar en avion")).isNotNull();
    }
}
