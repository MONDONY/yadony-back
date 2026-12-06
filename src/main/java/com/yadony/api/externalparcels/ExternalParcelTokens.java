package com.yadony.api.externalparcels;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * Jeton du lien public d'un colis hors Yadony, même patron que les liens d'invitation de {@code company/} : 32 octets
 * {@link SecureRandom} en base64url sans remplissage (43 caractères), empreinte SHA-256 en hexadécimal minuscule
 * (64 caractères) pour la recherche. Le jeton lui-même n'est conservé que chiffré, pour pouvoir repartager le lien.
 */
final class ExternalParcelTokens {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int TOKEN_BYTES = 32;
    private static final Pattern FORMAT = Pattern.compile("[A-Za-z0-9_-]{43}");

    private ExternalParcelTokens() {
    }

    /** Nouveau jeton imprévisible (43 caractères {@code [A-Za-z0-9_-]}). */
    static String newToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** Vrai si la chaîne a la forme d'un jeton (43 caractères {@code [A-Za-z0-9_-]}) ; ne dit rien de son existence. */
    static boolean isWellFormed(String token) {
        return token != null && FORMAT.matcher(token).matches();
    }

    /** Empreinte SHA-256 du jeton, en hexadécimal minuscule : la seule valeur utilisée pour chercher un colis. */
    static String hash(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 indisponible", e);
        }
    }
}
