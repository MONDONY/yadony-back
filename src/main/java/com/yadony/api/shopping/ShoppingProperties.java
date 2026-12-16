package com.yadony.api.shopping;

import com.yadony.api.common.YadonyBusinessException;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.http.HttpStatus;

/**
 * Réglages des colis achat en ligne (shopping). Détecté par {@code @ConfigurationPropertiesScan}.
 *
 * @param enabled                interrupteur ({@code YADONY_SHOPPING_ENABLED}) ; éteint, la création d'un colis achat
 *                               en ligne répond 404 {@code feature-disabled}. Les routes qui agissent sur un achat déjà
 *                               créé (accord, commandes, réception, carton) et les tâches planifiées ne le lisent pas :
 *                               un achat accepté continue de vivre drapeau éteint
 * @param minDaysBeforeDeparture délai minimal (en jours) entre la commande et le départ du trajet
 * @param deferralMaxDays        report maximal (en jours) d'une livraison
 * @param strayPickupDays        délai (en jours) laissé pour retirer un colis égaré
 * @param unknownMerchantDaysMin début de la fourchette de livraison (en jours) d'un site hors vitrine (« Autre site »)
 * @param unknownMerchantDaysMax fin de cette fourchette : 25 jours, prudent (délai inconnu, souvent hors d'Europe) ;
 *                               au-delà de {@code ShoppingMerchantCatalog.SLOW_DELIVERY_DAYS}, la date est figée
 * @param classicPathEnabled     le formulaire classique ({@code /bids/checkout}, {@code /announcements/{id}/bids})
 *                               accepte encore un bloc {@code shopping} (anciens builds de recette)
 * @param cashAllowed            une commande en ligne peut se proposer avec le transport payé en espèces à la livraison
 *                               ({@code YADONY_SHOPPING_CASH_ALLOWED}, lot 4, fermé par défaut) ; annoncé à l'app par
 *                               {@code GET /config/shopping-enabled}. Ne compte qu'à la création (proposition, liste des
 *                               trajets) : une discussion ou un accord en espèces déjà ouvert continue de vivre
 *                               interrupteur éteint
 */
@ConfigurationProperties(prefix = "yadony.shopping")
public record ShoppingProperties(@DefaultValue("false") boolean enabled,
                                 @DefaultValue("2") int minDaysBeforeDeparture,
                                 @DefaultValue("60") int deferralMaxDays,
                                 @DefaultValue("30") int strayPickupDays,
                                 @DefaultValue("10") int unknownMerchantDaysMin,
                                 @DefaultValue("25") int unknownMerchantDaysMax,
                                 @DefaultValue("true") boolean classicPathEnabled,
                                 @DefaultValue("false") boolean cashAllowed) {

    public ShoppingProperties {
        if (unknownMerchantDaysMin < 1 || unknownMerchantDaysMax > 60
                || unknownMerchantDaysMin > unknownMerchantDaysMax) {
            throw new IllegalStateException("yadony.shopping.unknown-merchant-days-min/max : 1 <= min <= max <= 60");
        }
    }

    /** Interrupteur éteint : 404 {@code feature-disabled}, à la création d'un colis achat en ligne seulement. */
    public void requireEnabled() {
        if (!enabled) {
            throw YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "feature-disabled",
                    "problem.feature-disabled.shopping");
        }
    }
}
