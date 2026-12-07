package com.yadony.api.common.tracking;

import java.security.SecureRandom;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Générateur des numéros de suivi {@code DON-XXXXXXXX}, partagé par les colis Yadony (bids) et les colis hors
 * Yadony : tous deux vivent dans le même espace de numéros.
 */
public final class TrackingNumbers {

    private static final String PREFIX = "DON-";
    private static final String CHARS = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
    private static final int SUFFIX_LENGTH = 8;
    /** « DON-ABCD1234 » ; le tiret peut manquer (« DONABCD1234 »). */
    private static final Pattern FORMAT = Pattern.compile("DON-?([A-Z0-9]{8})");
    private static final SecureRandom SECURE_RNG = new SecureRandom();

    private TrackingNumbers() {
    }

    /** Tire un numéro aléatoire, sans vérifier son unicité (voir {@link TrackingNumberAllocator}). */
    public static String random() {
        StringBuilder sb = new StringBuilder(PREFIX);
        for (int i = 0; i < SUFFIX_LENGTH; i++) {
            sb.append(CHARS.charAt(SECURE_RNG.nextInt(CHARS.length())));
        }
        return sb.toString();
    }

    /**
     * Saisie d'un numéro (lecteur de codes-barres, clavier) ramenée au format enregistré : espaces retirés, majuscules,
     * tiret rétabli (« don 77b1mn3p » devient {@code DON-77B1MN3P}). Vide si la saisie n'est pas un numéro de suivi.
     * Fonction pure, partagée par « Ajouter à mes colis » et le guichet des magasins.
     */
    public static Optional<String> normalize(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        Matcher m = FORMAT.matcher(raw.replaceAll("\\s+", "").toUpperCase(Locale.ROOT));
        return m.matches() ? Optional.of(PREFIX + m.group(1)) : Optional.empty();
    }
}
