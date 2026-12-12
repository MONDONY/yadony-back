package com.yadony.api.shopping;

import com.yadony.api.common.StorageKeys;
import com.yadony.api.common.YadonyBusinessException;
import org.springframework.http.HttpStatus;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.UUID;

/**
 * Contrôles partagés des saisies d'un achat en ligne : liens du marchand (panier, suivi) et captures téléversées par
 * l'expéditeur (panier, confirmation de commande). Une seule règle pour chaque sorte de saisie, avant toute écriture.
 */
final class ShoppingInputs {

    /** Préfixe des fichiers téléversés par l'expéditeur ({@code POST /bids/photos}). */
    static final String CAPTURE_PREFIX = "bids/";

    private ShoppingInputs() {
    }

    /**
     * Lien web du marchand : vide = aucun ; sinon une URL HTTPS avec un hôte (jamais {@code http:} ni
     * {@code javascript:}), d'au plus {@code maxLength} caractères une fois nettoyée. Refus : 422 {@code errorCode}.
     */
    static String httpsUrlOrNull(String raw, int maxLength, String errorCode) {
        if (isBlank(raw)) {
            return null;
        }
        String url = raw.strip();
        boolean valid = false;
        if (url.length() <= maxLength && url.toLowerCase(Locale.ROOT).startsWith("https://")) {
            try {
                URI uri = new URI(url);
                valid = "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null;
            } catch (URISyntaxException e) {
                valid = false;
            }
        }
        if (!valid) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, errorCode, "problem." + errorCode);
        }
        return url;
    }

    /**
     * Clé d'une capture de l'expéditeur : vide = aucune ; sinon produite par le serveur pour cet expéditeur, donc sous
     * {@code bids/{senderId}/} (même contrôle que {@code BidPhotoService.attachPhotos}), d'au plus {@code maxLength}
     * caractères. La vue signe la clé stockée : elle ne doit jamais pointer sur l'objet d'un autre (KYC, suivi, photos
     * d'autrui). Refus : 422 {@code invalid-photo-key}.
     */
    static String ownedCaptureKeyOrNull(String raw, UUID senderId, int maxLength) {
        if (isBlank(raw)) {
            return null;
        }
        String key = raw.strip();
        if (key.length() > maxLength || !StorageKeys.isOwnedKey(key, CAPTURE_PREFIX + senderId + "/")) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "invalid-photo-key",
                    "problem.invalid-photo-key");
        }
        return key;
    }

    static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
