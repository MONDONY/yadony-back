package com.yadony.api.shopping;

import com.yadony.api.common.StorageKeys;
import com.yadony.api.common.YadonyBusinessException;
import com.yadony.api.matching.reception.ReceptionPhones;
import org.springframework.http.HttpStatus;

import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Contrôles partagés des saisies d'un achat en ligne : liens du marchand (panier, suivi, page d'un article), tous
 * servis à l'autre partie qui les ouvre, donc tous « publics » (ni identifiant ni fragment), et images téléversées par
 * l'expéditeur (capture du panier, confirmation de commande, photo d'un article). Une seule règle pour chaque sorte de
 * saisie, avant toute écriture.
 */
final class ShoppingInputs {

    /** Préfixe des fichiers téléversés par l'expéditeur ({@code POST /bids/photos}). */
    static final String CAPTURE_PREFIX = "bids/";

    private static final String HTTPS = "https://";

    /** Blancs Unicode (espaces insécables, retours à la ligne...) : regroupés en une espace dans un texte affiché. */
    private static final Pattern WHITESPACE = Pattern.compile("\\s+", Pattern.UNICODE_CHARACTER_CLASS);

    private ShoppingInputs() {
    }

    /**
     * Lien web du marchand : vide = aucun ; sinon un lien qui commence par {@code https://} (casse indifférente), avec
     * un hôte non vide, sans espace, caractère de contrôle, caractère de format invisible ni contre-oblique, d'au plus
     * {@code maxLength} caractères une fois nettoyé. Volontairement plus souple que {@code java.net.URI} : les liens
     * réels des marchands portent des crochets ou accolades non encodés, des hôtes avec {@code _} ou des noms de
     * domaine accentués. Le serveur n'ouvre jamais ce lien ; {@code javascript:}, {@code data:} et {@code http:}
     * restent refusés. Le contre-oblique est lu comme « / » par les navigateurs :
     * {@code https://\/www.dhl.com@evil.example/} ouvre {@code evil.example} alors que ce contrôle lirait un autre
     * hôte. Refus : 422 {@code errorCode}.
     */
    private static String httpsUrlOrNull(String raw, int maxLength, String errorCode) {
        if (isBlank(raw)) {
            return null;
        }
        String url = raw.strip();
        if (url.length() > maxLength || !url.regionMatches(true, 0, HTTPS, 0, HTTPS.length())
                || url.indexOf('\\') >= 0 || hasSpaceOrControl(url) || host(url.substring(HTTPS.length())).isEmpty()) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, errorCode, "problem." + errorCode);
        }
        return url;
    }

    /**
     * Lien public d'une page du marchand (article de la sélection), que le voyageur ouvre dans son navigateur : les
     * règles de {@link #httpsUrlOrNull} (dont aucun contre-oblique ni caractère de format), plus aucun identifiant dans
     * l'autorité ({@code https://u:p@hôte}, qui peut aussi maquiller l'hôte affiché) et aucun fragment ({@code #}).
     * Obligatoire : vide ou absent est refusé. Refus : 422 {@code errorCode}.
     */
    static String publicHttpsUrl(String raw, int maxLength, String errorCode) {
        String url = publicHttpsUrlOrNull(raw, maxLength, errorCode);
        if (url == null) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, errorCode, "problem." + errorCode);
        }
        return url;
    }

    /**
     * Lien public facultatif (panier, suivi du transporteur), servi à l'autre partie qui l'ouvre dans son navigateur :
     * vide = aucun ; sinon les règles de {@link #publicHttpsUrl} (ni identifiant dans l'autorité, ni fragment).
     * {@code https://www.dhl.com@evil.example/} affiche un hôte de confiance et mène ailleurs. Refus : 422
     * {@code errorCode}.
     */
    static String publicHttpsUrlOrNull(String raw, int maxLength, String errorCode) {
        String url = httpsUrlOrNull(raw, maxLength, errorCode);
        if (url != null && (url.indexOf('#') >= 0 || authority(url.substring(HTTPS.length())).indexOf('@') >= 0)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, errorCode, "problem." + errorCode);
        }
        return url;
    }

    /**
     * Hôte d'un lien {@code https://} tel que le navigateur l'ouvrirait (après d'éventuels identifiants, sans port),
     * sans contrôle ni refus : vide si le lien est absent ou n'est pas en https. Sert à reconnaître la boutique d'un
     * article avant le contrôle de son lien ({@link #publicHttpsUrl} refuse ensuite ce qui doit l'être).
     */
    static String httpsHost(String raw) {
        if (isBlank(raw)) {
            return "";
        }
        String url = raw.strip();
        if (!url.regionMatches(true, 0, HTTPS, 0, HTTPS.length())) {
            return "";
        }
        return host(url.substring(HTTPS.length()));
    }

    /**
     * Blanc, caractère de contrôle ou caractère de format invisible ({@code Character.FORMAT} : marques et
     * renversements de sens d'écriture, largeur nulle, U+FEFF), qui peuvent déguiser l'hôte ou la fin du lien affichés.
     */
    private static boolean hasSpaceOrControl(String value) {
        return value.codePoints().anyMatch(cp -> Character.isWhitespace(cp) || Character.isSpaceChar(cp)
                || Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT);
    }

    /** Autorité du lien (après {@code https://}) : identifiants, hôte et port, sans chemin, requête ni fragment. */
    private static String authority(String afterScheme) {
        int end = afterScheme.length();
        for (char stop : new char[]{'/', '?', '#'}) {
            int at = afterScheme.indexOf(stop);
            if (at >= 0 && at < end) {
                end = at;
            }
        }
        return afterScheme.substring(0, end);
    }

    /** Hôte du lien (après {@code https://}) : sans chemin, requête, fragment, identifiants ni port. */
    private static String host(String afterScheme) {
        String authority = authority(afterScheme);
        String hostAndPort = authority.substring(authority.lastIndexOf('@') + 1);
        if (hostAndPort.startsWith("[")) {
            int close = hostAndPort.indexOf(']');
            return close > 1 ? hostAndPort.substring(0, close + 1) : "";
        }
        int colon = hostAndPort.indexOf(':');
        return colon >= 0 ? hostAndPort.substring(0, colon) : hostAndPort;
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

    /**
     * Numéro que le livreur du marchand appellera : vide = aucun ; sinon international ({@code +} ou {@code 00} et
     * l'indicatif), rendu en E.164. Un numéro national est refusé, l'indicatif ne se devine pas. Refus : 422
     * {@code shopping-invalid-phone}.
     */
    static String deliveryPhoneOrNull(String raw) {
        String phone = visibleText(raw);
        if (phone.isEmpty()) {
            return null;
        }
        return ReceptionPhones.toE164(phone).orElseThrow(() -> YadonyBusinessException.localized(
                HttpStatus.UNPROCESSABLE_ENTITY, "shopping-invalid-phone", "problem.shopping-invalid-phone"));
    }

    static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * Texte libre tel que l'autre partie le lira (nom d'un article, de la boutique, numéro de commande, adresse,
     * commentaire) : caractères de format invisibles retirés ({@code Character.FORMAT} : largeur nulle, marques et
     * renversements de sens d'écriture, U+FEFF...), qui pourraient masquer ou retourner le texte affiché, blancs
     * Unicode regroupés en une espace, puis rogné. Absent = vide.
     */
    static String visibleText(String raw) {
        if (raw == null) {
            return "";
        }
        String visible = raw.codePoints()
                .filter(cp -> Character.getType(cp) != Character.FORMAT)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
                .toString();
        return WHITESPACE.matcher(visible).replaceAll(" ").strip();
    }

    /**
     * Caractère de contrôle ISO restant après {@link #visibleText} (les retours à la ligne y sont déjà des espaces) :
     * jamais montré, et NUL est refusé par la base (500).
     */
    static boolean hasControlCharacter(String text) {
        return text.chars().anyMatch(Character::isISOControl);
    }
}
