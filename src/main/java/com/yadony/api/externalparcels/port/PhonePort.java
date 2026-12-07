package com.yadony.api.externalparcels.port;

import java.util.Optional;
import java.util.UUID;

/**
 * Les numéros de téléphone vus depuis {@code externalparcels/}. Implémenté dans {@code matching/reception/}
 * ({@code ExternalParcelPhoneAdapter}) : mêmes règles de normalisation et de confiance que le destinataire d'un colis.
 */
public interface PhonePort {

    /**
     * Numéro E.164 : un numéro international (« + » ou « 00 ») est lu tel quel ; un numéro local reçoit l'indicatif du
     * pays {@code defaultCountryIso} seulement s'il suit le plan de numérotation de ce pays (longueur, premiers
     * chiffres, « 0 » de tête en France). Vide si le numéro est illisible, si le pays est inconnu ou hors des plans
     * connus, ou si le numéro local ne suit pas le plan : on ne devine jamais.
     *
     * <p>Le pays par défaut est celui du côté du trajet où vit la personne : le départ pour l'expéditeur, l'arrivée pour
     * le destinataire ({@code ExternalParcelService#create}). Plus juste que le pays du créateur (une société parisienne
     * enregistre des destinataires à Dakar) ou que le pays du magasin (même ville que le départ) ; le code pays du
     * trajet est toujours posé depuis V299 (déduit de la ville à défaut du client).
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
