package com.yadony.api.common.tracking;

import java.security.SecureRandom;

/**
 * Générateur des numéros de suivi {@code DON-XXXXXXXX}, partagé par les colis Yadony (bids) et les colis hors
 * Yadony : tous deux vivent dans le même espace de numéros.
 */
public final class TrackingNumbers {

    private static final String PREFIX = "DON-";
    private static final String CHARS = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
    private static final int SUFFIX_LENGTH = 8;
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
}
