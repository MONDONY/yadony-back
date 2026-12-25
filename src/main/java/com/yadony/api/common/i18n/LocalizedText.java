package com.yadony.api.common.i18n;

import java.util.Map;

/**
 * Un même texte dans toutes les langues de l'application, pour ce qui est écrit une fois et lu par plusieurs personnes
 * (messages système d'une conversation). Créé par {@link MessagesResolver#inEveryLanguage}.
 *
 * @param text       texte par défaut, seul lu par les versions de l'app qui ignorent {@code byLanguage}
 * @param byLanguage texte par code de langue ({@link AppLanguage#code()})
 */
public record LocalizedText(String text, Map<String, String> byLanguage) {

    public LocalizedText {
        byLanguage = Map.copyOf(byLanguage);
    }
}
