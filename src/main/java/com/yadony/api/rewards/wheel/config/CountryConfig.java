package com.yadony.api.rewards.wheel.config;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Un pays où la roue peut s'ouvrir, repéré par l'indicatif téléphonique. {@code country} et
 * {@code legalStatus} sont calculés par le serveur à partir de l'indicatif : ce que l'admin envoie est ignoré.
 */
public record CountryConfig(String callingCode, String country, Boolean open, LegalStatus legalStatus) {

    /** Pays desservis, dans l'ordre d'affichage. L'indicatif 1 couvre les États-Unis et le Canada. */
    static final Map<String, String> KNOWN = knownCountries();

    private static Map<String, String> knownCountries() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("33", "FR");
        m.put("221", "SN");
        m.put("225", "CI");
        m.put("223", "ML");
        m.put("237", "CM");
        m.put("32", "BE");
        m.put("41", "CH");
        m.put("1", "US/CA");
        m.put("44", "GB");
        return java.util.Collections.unmodifiableMap(m);
    }

    /** France ouverte à la roue ; Côte d'Ivoire soumise à autorisation ; les autres à vérifier. */
    static LegalStatus legalStatusOf(String callingCode) {
        return switch (callingCode) {
            case "33" -> LegalStatus.OPEN;
            case "225" -> LegalStatus.AUTHORIZATION_REQUIRED;
            default -> LegalStatus.TO_CHECK;
        };
    }

    /** Pays complété (country, legalStatus) pour un indicatif connu. */
    static CountryConfig of(String callingCode, boolean open) {
        return new CountryConfig(callingCode, KNOWN.get(callingCode), open, legalStatusOf(callingCode));
    }

    /** Tous les pays desservis, la France seule ouverte. */
    static List<CountryConfig> defaults() {
        return KNOWN.keySet().stream().map(code -> of(code, "33".equals(code))).toList();
    }
}
