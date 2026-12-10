package com.yadony.api.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("PersonNameSearch : saisie et fragments SQL de la recherche par nom")
class PersonNameSearchTest {

    @Test
    @DisplayName("nettoyage : espaces, @ initial, casse, accents, séparateurs, longueur bornée")
    void normalize_rules() {
        assertThat(PersonNameSearch.normalize("  @Koro_D  ")).isEqualTo("koro_d");
        assertThat(PersonNameSearch.normalize("@@ koro")).isEqualTo("koro");
        assertThat(PersonNameSearch.normalize("Aïssatou   NDIAYE")).isEqualTo("aissatou ndiaye");
        assertThat(PersonNameSearch.normalize("Marie-Claire")).isEqualTo("marie claire");
        assertThat(PersonNameSearch.normalize("N’Diaye")).isEqualTo("n diaye");
        assertThat(PersonNameSearch.normalize("N'Diaye")).isEqualTo("n diaye");
        assertThat(PersonNameSearch.normalize(null)).isEmpty();
        assertThat(PersonNameSearch.normalize("a".repeat(100))).hasSize(PersonNameSearch.MAX_QUERY_LENGTH);
        assertThat(PersonNameSearch.normalize("a".repeat(63) + " b")).hasSize(PersonNameSearch.MAX_QUERY_LENGTH - 1);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"k", " k ", "@k", " @ k", "@@", "   ", "é"})
    @DisplayName("moins de 2 caractères après nettoyage : trop court")
    void tooShort(String raw) {
        assertThat(PersonNameSearch.tooShort(PersonNameSearch.normalize(raw))).isTrue();
    }

    @Test
    @DisplayName("2 caractères suffisent")
    void twoCharsAreEnough() {
        assertThat(PersonNameSearch.tooShort(PersonNameSearch.normalize("@ko"))).isFalse();
    }

    @Test
    @DisplayName("% _ et \\ de la saisie sont échappés, motifs préfixe et mot")
    void params_escapeLikeWildcards() {
        MapSqlParameterSource params = PersonNameSearch.params("a%b_c\\d");
        assertThat(params.getValue("prefix")).isEqualTo("a\\%b\\_c\\\\d%");
        assertThat(params.getValue("word")).isEqualTo("% a\\%b\\_c\\\\d%");
        assertThat(params.getValue("foldFrom").toString()).hasSameSizeAs(params.getValue("foldTo").toString());
    }

    @Test
    @DisplayName("exclusions : l'appelant et les comptes masqués, rien quand ils sont absents")
    void exclusions() {
        UUID viewer = UUID.randomUUID();
        UUID blocked = UUID.randomUUID();
        MapSqlParameterSource params = new MapSqlParameterSource();

        assertThat(PersonNameSearch.exclusions(params, viewer, Set.of(blocked)))
                .isEqualTo(" AND u.id <> :viewerId AND u.id NOT IN (:excludedIds)");
        assertThat(params.getValue("viewerId")).isEqualTo(viewer);
        assertThat(params.getValue("excludedIds")).isEqualTo(Set.of(blocked));
        assertThat(PersonNameSearch.exclusions(new MapSqlParameterSource(), null, List.of())).isEmpty();
        assertThat(PersonNameSearch.exclusions(new MapSqlParameterSource(), null, null)).isEmpty();
    }

    @Test
    @DisplayName("fragments : colonnes repliées, raison sociale réservée au professionnel")
    void sqlFragments() {
        assertThat(PersonNameSearch.nameColumns())
                .contains("AS fn", "AS ln", "AS un", "AS bn", "AS pn", "u.traveler_status = 'PROFESSIONAL'");
        assertThat(PersonNameSearch.matches()).contains(":prefix", ":word");
        assertThat(PersonNameSearch.prefixRank()).startsWith("CASE WHEN").doesNotContain(":word");
    }
}
