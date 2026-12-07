package com.yadony.api.externalparcels;

import com.yadony.api.common.YadonyBusinessException;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.http.HttpStatus;

import java.time.Duration;

/**
 * Réglages des colis hors Yadony. Détecté par {@code @ConfigurationPropertiesScan}.
 *
 * @param enabled               interrupteur ({@code YADONY_EXTERNAL_PARCELS_ENABLED}) ; éteint, les points d'accès
 *                              répondent 404 {@code feature-disabled}
 * @param maxPerTrip            plafond de colis hors Yadony par trajet
 * @param deliveryQuestionDelay délai entre l'arrivée et la question « le colis est-il livré ? »
 * @param retention             durée de conservation des données personnelles avant anonymisation
 * @param publicBaseUrl         base des liens publics de suivi
 * @param appDownloadUrl        page de téléchargement de l'app, citée dans les messages aux parties
 * @param cron                  rythme de la tâche planifiée
 * @param claimMaxAge           âge maximal (depuis la création) d'un colis que « Ajouter à mes colis » accepte : au-delà,
 *                              un numéro réattribué à un autre titulaire ne retrouverait pas les colis de l'ancien
 * @param claimClosedGrace      délai pendant lequel un colis clos (livré, rendu, annulé) reste ajoutable
 * @param openRetentionGrace    délai ajouté à {@code retention} pour un colis jamais clos : créé depuis plus de
 *                              {@code retention + openRetentionGrace} (13 mois), il est anonymisé quel que soit son
 *                              statut, faute de quoi un colis resté « en cours » garderait ses données pour toujours
 * @param tripCloseGrace        durée pendant laquelle un colis hors Yadony jamais clos retient son trajet « En cours » :
 *                              au-delà de ce délai après le départ du trajet, seuls les colis arrivés depuis moins de
 *                              ce délai le retiennent encore ; les autres gardent leur question de livraison mais ne
 *                              bloquent plus la fin du trajet
 */
@ConfigurationProperties(prefix = "yadony.external-parcels")
public record ExternalParcelsProperties(@DefaultValue("false") boolean enabled,
                                        @DefaultValue("50") int maxPerTrip,
                                        @DefaultValue("PT24H") Duration deliveryQuestionDelay,
                                        @DefaultValue("P365D") Duration retention,
                                        @DefaultValue("https://yadony.com") String publicBaseUrl,
                                        @DefaultValue("https://yadony.com/app") String appDownloadUrl,
                                        @DefaultValue("0 0/15 * * * *") String cron,
                                        @DefaultValue("P90D") Duration claimMaxAge,
                                        @DefaultValue("P30D") Duration claimClosedGrace,
                                        @DefaultValue("P30D") Duration openRetentionGrace,
                                        @DefaultValue("P30D") Duration tripCloseGrace) {

    /** Interrupteur éteint : 404 {@code feature-disabled} sur tous les points d'accès des colis hors Yadony. */
    public void requireEnabled() {
        if (!enabled) {
            throw YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "feature-disabled",
                    "problem.feature-disabled.external-parcels");
        }
    }

    /** Lien public de suivi d'un colis : {@code publicBaseUrl/c/{jeton}}, sans barre finale en double. */
    public String trackingUrl(String token) {
        String base = publicBaseUrl.endsWith("/") ? publicBaseUrl.substring(0, publicBaseUrl.length() - 1)
                : publicBaseUrl;
        return base + "/c/" + token;
    }
}
