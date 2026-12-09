package com.yadony.api.vitrine;

import com.yadony.api.common.YadonyBusinessException;
import org.springframework.http.HttpStatus;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Phrase d'accroche du GP Pro : 40 caractères au plus après trim, ni numéro ni lien. Contrôle automatique à
 * l'enregistrement, sans vérification humaine. Vide ou null efface la phrase.
 */
public final class TaglinePolicy {

    public static final int MAX_LENGTH = 40;

    /** Six chiffres ou plus d'affilée, une fois les espaces, points, tirets, barres obliques et parenthèses retirés. */
    private static final Pattern PHONE = Pattern.compile("\\d{6,}");
    private static final Pattern SEPARATORS = Pattern.compile("[\\s./()\\-]+");
    /** Nom de domaine : un mot collé à une extension connue (« gpdakar.com », « gp-express.sn »). */
    private static final Pattern DOMAIN = Pattern.compile(
            "[\\p{L}0-9-]+\\.(com|net|org|fr|info|biz|io|co|me|app|shop|store|site|online|xyz|link|ly|to|tv|gg"
                    + "|africa|sn|ci|ml|cm|bf|gn|tg|bj|ne|ga|cg|cd|mr|ma|dz|tn|be|ch|ca|us|uk|de|es|it|pt|eu)\\b");

    private TaglinePolicy() {
    }

    /** Phrase à enregistrer, ou null pour l'effacer. Lève 422 si elle est trop longue ou contient un contact. */
    public static String normalize(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.codePointCount(0, trimmed.length()) > MAX_LENGTH) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "vitrine-tagline-too-long",
                    "problem.vitrine-tagline-too-long");
        }
        if (containsContact(trimmed)) {
            throw YadonyBusinessException.localized(HttpStatus.UNPROCESSABLE_ENTITY, "vitrine-tagline-contact",
                    "problem.vitrine-tagline-contact");
        }
        return trimmed;
    }

    /** Vrai si la phrase contient un numéro ou un lien. Les chiffres pleine chasse comptent comme des chiffres. */
    static boolean containsContact(String text) {
        String folded = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        if (PHONE.matcher(SEPARATORS.matcher(folded).replaceAll("")).find()) {
            return true;
        }
        return folded.contains("http") || folded.contains("www.") || folded.contains("@")
                || DOMAIN.matcher(folded).find();
    }
}
