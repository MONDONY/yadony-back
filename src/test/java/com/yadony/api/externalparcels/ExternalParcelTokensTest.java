package com.yadony.api.externalparcels;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ExternalParcelTokensTest {

    @Test
    void newToken_is43Base64UrlCharactersWithoutPadding() {
        assertThat(ExternalParcelTokens.newToken()).matches("[A-Za-z0-9_-]{43}");
    }

    @Test
    void newToken_neverRepeats() {
        Set<String> tokens = new HashSet<>();
        for (int i = 0; i < 1000; i++) {
            tokens.add(ExternalParcelTokens.newToken());
        }
        assertThat(tokens).hasSize(1000);
    }

    @Test
    void hash_isLowercaseSha256Hex_stableAndDistinct() {
        // SHA-256("abc"), valeur de référence du standard.
        assertThat(ExternalParcelTokens.hash("abc"))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
        assertThat(ExternalParcelTokens.hash("abc")).isEqualTo(ExternalParcelTokens.hash("abc"));
        assertThat(ExternalParcelTokens.hash("abd")).isNotEqualTo(ExternalParcelTokens.hash("abc"));
    }
}
