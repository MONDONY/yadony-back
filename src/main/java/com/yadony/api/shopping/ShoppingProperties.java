package com.yadony.api.shopping;

import com.yadony.api.common.YadonyBusinessException;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.http.HttpStatus;

/**
 * Réglages des colis achat en ligne (shopping). Détecté par {@code @ConfigurationPropertiesScan}.
 *
 * @param enabled                interrupteur ({@code YADONY_SHOPPING_ENABLED}) ; éteint, les points d'accès
 *                               répondent 404 {@code feature-disabled}
 * @param minDaysBeforeDeparture délai minimal (en jours) entre la commande et le départ du trajet
 * @param deferralMaxDays        report maximal (en jours) d'une livraison
 * @param strayPickupDays        délai (en jours) laissé pour retirer un colis égaré
 */
@ConfigurationProperties(prefix = "yadony.shopping")
public record ShoppingProperties(@DefaultValue("false") boolean enabled,
                                 @DefaultValue("2") int minDaysBeforeDeparture,
                                 @DefaultValue("60") int deferralMaxDays,
                                 @DefaultValue("30") int strayPickupDays) {

    /** Interrupteur éteint : 404 {@code feature-disabled} sur tous les points d'accès du shopping. */
    public void requireEnabled() {
        if (!enabled) {
            throw YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "feature-disabled",
                    "problem.feature-disabled.shopping");
        }
    }
}
