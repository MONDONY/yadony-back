package com.yadony.api.shopping;

import com.yadony.api.common.YadonyBusinessException;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.http.HttpStatus;

/**
 * Réglages des colis achat en ligne (shopping). Détecté par {@code @ConfigurationPropertiesScan}.
 *
 * @param enabled                interrupteur ({@code YADONY_SHOPPING_ENABLED}) ; éteint, la création d'un colis achat
 *                               en ligne répond 404 {@code feature-disabled}. Les routes qui agissent sur un achat déjà
 *                               créé (accord, commandes, réception, carton) et les tâches planifiées ne le lisent pas :
 *                               un achat accepté continue de vivre drapeau éteint
 * @param minDaysBeforeDeparture délai minimal (en jours) entre la livraison chez le voyageur et le départ du trajet,
 *                               de 0 à 365 (contrôlé au démarrage)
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
 * @param posthogGateEnabled     réserve le shopping, interrupteur allumé, aux comptes du drapeau PostHog
 *                               {@code shopping-achat-en-ligne} ({@code YADONY_SHOPPING_POSTHOG_GATE_ENABLED}, éteint par
 *                               défaut : tout compte, aucun appel à PostHog). Allumé, un compte hors drapeau reçoit le
 *                               404 {@code feature-disabled} de l'interrupteur éteint, et PostHog injoignable ferme
 *                               l'accès ({@link PosthogShoppingAccountGate}). Création et recherche de voyageurs
 *                               seulement : un achat déjà créé continue de vivre pour tous
 * @param posthogProjectKey      clé de projet PostHog ({@code phc_...}, {@code YADONY_POSTHOG_PROJECT_KEY}) : publique
 *                               (l'app l'embarque), jamais écrite dans un journal pour autant ({@link #toString()} la
 *                               masque). Vide, filtre allumé : tout compte est refusé
 * @param posthogHost            hôte de l'API PostHog ({@code YADONY_POSTHOG_HOST}, européen par défaut), sans barre
 *                               finale ; vide = hôte européen
 * @param logosEnabled           logos des boutiques montrés par l'app ({@code YADONY_SHOPPING_LOGOS_ENABLED}). Faux par
 *                               défaut : l'app écrit alors le nom seul, sans nouvelle version à publier
 * @param tripOptionRequired     seuls les trajets avec l'option « Je reçois des achats en ligne » sont proposés
 *                               ({@code YADONY_SHOPPING_TRIP_OPTION_REQUIRED}). Faux par défaut : ils passent devant les
 *                               autres, qui restent visibles
 */
@ConfigurationProperties(prefix = "yadony.shopping")
public record ShoppingProperties(@DefaultValue("false") boolean enabled,
                                 @DefaultValue("2") int minDaysBeforeDeparture,
                                 @DefaultValue("60") int deferralMaxDays,
                                 @DefaultValue("30") int strayPickupDays,
                                 @DefaultValue("10") int unknownMerchantDaysMin,
                                 @DefaultValue("25") int unknownMerchantDaysMax,
                                 @DefaultValue("true") boolean classicPathEnabled,
                                 @DefaultValue("false") boolean cashAllowed,
                                 @DefaultValue("false") boolean posthogGateEnabled,
                                 String posthogProjectKey,
                                 @DefaultValue(ShoppingProperties.DEFAULT_POSTHOG_HOST) String posthogHost,
                                 @DefaultValue("false") boolean logosEnabled,
                                 @DefaultValue("false") boolean tripOptionRequired) {

    /** Marge maximale (en jours) entre la livraison et le départ : au-delà, un réglage manifestement faux. */
    static final int MAX_MIN_DAYS_BEFORE_DEPARTURE = 365;

    /** Hôte européen de PostHog (projets Yadony). */
    static final String DEFAULT_POSTHOG_HOST = "https://eu.i.posthog.com";

    @ConstructorBinding
    public ShoppingProperties {
        // Négative, la marge ferait lister des trajets qui partent avant la livraison et accepter une livraison après
        // le départ (CFG-06) : démarrage refusé, comme pour la fourchette « Autre site ».
        if (minDaysBeforeDeparture < 0 || minDaysBeforeDeparture > MAX_MIN_DAYS_BEFORE_DEPARTURE) {
            throw new IllegalStateException("yadony.shopping.min-days-before-departure : 0 <= jours <= "
                    + MAX_MIN_DAYS_BEFORE_DEPARTURE);
        }
        if (unknownMerchantDaysMin < 1 || unknownMerchantDaysMax > 60
                || unknownMerchantDaysMin > unknownMerchantDaysMax) {
            throw new IllegalStateException("yadony.shopping.unknown-merchant-days-min/max : 1 <= min <= max <= 60");
        }
        posthogProjectKey = posthogProjectKey == null ? "" : posthogProjectKey.strip();
        posthogHost = posthogHost == null || posthogHost.isBlank() ? DEFAULT_POSTHOG_HOST
                : posthogHost.strip().replaceAll("/+$", "");
    }

    /** Arité d'avant le filtre des comptes par PostHog : filtre éteint, sans clé, hôte européen. */
    public ShoppingProperties(boolean enabled, int minDaysBeforeDeparture, int deferralMaxDays, int strayPickupDays,
                              int unknownMerchantDaysMin, int unknownMerchantDaysMax, boolean classicPathEnabled,
                              boolean cashAllowed) {
        this(enabled, minDaysBeforeDeparture, deferralMaxDays, strayPickupDays, unknownMerchantDaysMin,
                unknownMerchantDaysMax, classicPathEnabled, cashAllowed, false, "", DEFAULT_POSTHOG_HOST);
    }

    /** Arité d'avant l'interrupteur des logos : logos éteints. */
    public ShoppingProperties(boolean enabled, int minDaysBeforeDeparture, int deferralMaxDays, int strayPickupDays,
                              int unknownMerchantDaysMin, int unknownMerchantDaysMax, boolean classicPathEnabled,
                              boolean cashAllowed, boolean posthogGateEnabled, String posthogProjectKey,
                              String posthogHost) {
        this(enabled, minDaysBeforeDeparture, deferralMaxDays, strayPickupDays, unknownMerchantDaysMin,
                unknownMerchantDaysMax, classicPathEnabled, cashAllowed, posthogGateEnabled, posthogProjectKey,
                posthogHost, false);
    }

    /** Arité d'avant l'option du voyageur : les trajets sans l'option restent proposés. */
    public ShoppingProperties(boolean enabled, int minDaysBeforeDeparture, int deferralMaxDays, int strayPickupDays,
                              int unknownMerchantDaysMin, int unknownMerchantDaysMax, boolean classicPathEnabled,
                              boolean cashAllowed, boolean posthogGateEnabled, String posthogProjectKey,
                              String posthogHost, boolean logosEnabled) {
        this(enabled, minDaysBeforeDeparture, deferralMaxDays, strayPickupDays, unknownMerchantDaysMin,
                unknownMerchantDaysMax, classicPathEnabled, cashAllowed, posthogGateEnabled, posthogProjectKey,
                posthogHost, logosEnabled, false);
    }

    /** Interrupteur éteint : 404 {@code feature-disabled}, à la création d'un colis achat en ligne seulement. */
    public void requireEnabled() {
        if (!enabled) {
            throw featureDisabled();
        }
    }

    /**
     * Le refus du shopping fermé : 404 {@code feature-disabled}. Le même pour l'interrupteur éteint et pour un compte
     * hors du drapeau PostHog, pour ne rien révéler de la fonction.
     */
    static YadonyBusinessException featureDisabled() {
        return YadonyBusinessException.localized(HttpStatus.NOT_FOUND, "feature-disabled",
                "problem.feature-disabled.shopping");
    }

    /** Sans la clé de projet PostHog : un journal ou un rapport d'erreur qui cite les réglages ne la montre jamais. */
    @Override
    public String toString() {
        return "ShoppingProperties[enabled=" + enabled + ", minDaysBeforeDeparture=" + minDaysBeforeDeparture
                + ", deferralMaxDays=" + deferralMaxDays + ", strayPickupDays=" + strayPickupDays
                + ", unknownMerchantDaysMin=" + unknownMerchantDaysMin + ", unknownMerchantDaysMax="
                + unknownMerchantDaysMax + ", classicPathEnabled=" + classicPathEnabled + ", cashAllowed="
                + cashAllowed + ", posthogGateEnabled=" + posthogGateEnabled + ", posthogProjectKey="
                + (posthogProjectKey.isEmpty() ? "<absente>" : "<masquée>") + ", posthogHost=" + posthogHost
                + ", logosEnabled=" + logosEnabled + ", tripOptionRequired=" + tripOptionRequired + "]";
    }
}
