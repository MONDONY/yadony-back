package com.yadony.api.externalparcels.port;

import java.util.Optional;
import java.util.UUID;

/**
 * Les numéros de téléphone vus depuis {@code externalparcels/}. Implémenté dans {@code matching/reception/}
 * ({@code ExternalParcelPhoneAdapter}) : mêmes règles de normalisation et de confiance que le destinataire d'un colis.
 */
public interface PhonePort {

    /**
     * Numéro E.164 : un numéro international est lu tel quel, un numéro local reçoit l'indicatif du pays
     * {@code defaultCountryIso}. Vide si le numéro est illisible ou le pays inconnu : on ne devine jamais.
     */
    Optional<String> toE164(String raw, String defaultCountryIso);

    /**
     * Clé de comparaison d'un numéro : empreinte HMAC des chiffres seuls (« 00 » initial retiré), jamais le numéro en
     * clair. Deux écritures d'un même numéro donnent la même clé.
     */
    String digitsKey(String e164);

    /**
     * Numéro de confiance du compte : celui vérifié par SMS (Firebase), sinon le numéro déclaré validé par Yadony
     * (niveau YADONY_VERIFIED). Un numéro simplement déclaré ne compte jamais. Vide si le compte n'en a pas.
     */
    Optional<String> trustedPhoneOf(UUID userId);
}
