package com.yadony.api.messaging;

import com.yadony.api.common.i18n.LocalizedText;

import java.util.Set;

import static org.mockito.ArgumentMatchers.argThat;

/**
 * Message système reconnu à son texte par défaut, celui que lisent les anciennes versions de l'app. Il doit aussi porter
 * les deux langues : les participants d'une conversation n'ont pas toujours la même.
 */
final class SystemTextMatchers {

    private SystemTextMatchers() {
    }

    static LocalizedText text(String expected) {
        return argThat(t -> inBothLanguages(t) && t.text().equals(expected));
    }

    static LocalizedText textContaining(String expected) {
        return argThat(t -> inBothLanguages(t) && t.text().contains(expected));
    }

    private static boolean inBothLanguages(LocalizedText text) {
        return text != null && text.byLanguage().keySet().equals(Set.of("fr", "en"))
                && text.byLanguage().containsValue(text.text());
    }
}
