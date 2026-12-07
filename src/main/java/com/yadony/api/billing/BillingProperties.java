package com.yadony.api.billing;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration de l'abonnement PRO.
 *
 * <p>Détecté automatiquement : {@code @ConfigurationPropertiesScan} est actif
 * sur {@code YadonyBackApplication}.
 */
@ConfigurationProperties(prefix = "yadony.billing")
public record BillingProperties(
        Boolean schedulerEnabled,
        Integer legacyGraceDays,
        Integer dunningGraceDays,
        String priceMonthly,
        String priceYearly,
        String successUrl,
        String cancelUrl,
        String portalReturnUrl,
        Integer trialDays,
        Integer companyTrialDays
) {

    /** Plus longue période d'essai que Stripe accepte pour {@code trial_period_days}. */
    public static final int MAX_TRIAL_DAYS = 730;

    /**
     * Refuse au démarrage une durée d'essai que Stripe rejetterait : mieux vaut un message clair au
     * déploiement qu'un Checkout qui échoue pour chaque abonné, ou qu'une durée rabotée en silence
     * (l'essai annoncé au portail ne serait plus celui que le réglage dit). Une valeur nulle ou
     * négative reste valide : elle signifie « pas d'essai ».
     */
    public BillingProperties {
        requireTrialWithinStripeLimit("yadony.billing.trial-days (YADONY_BILLING_TRIAL_DAYS)", trialDays);
        requireTrialWithinStripeLimit("yadony.billing.company-trial-days (YADONY_BILLING_COMPANY_TRIAL_DAYS)",
                companyTrialDays);
    }

    private static void requireTrialWithinStripeLimit(String setting, Integer days) {
        if (days != null && days > MAX_TRIAL_DAYS) {
            throw new IllegalArgumentException(setting + " vaut " + days + " : Stripe n'accepte pas un essai de plus de "
                    + MAX_TRIAL_DAYS + " jours. Choisir une durée de " + MAX_TRIAL_DAYS + " jours au plus.");
        }
    }

    /**
     * Interrupteur général des tâches planifiées de downgrade.
     *
     * <p>Faux par défaut, volontairement : déployer le lot 1 sans le lot 2
     * lancerait un compte à rebours d'expiration sur des comptes qui n'ont
     * encore aucun moyen de payer. À passer à vrai seulement une fois le
     * parcours de paiement vérifié en production.
     */
    public boolean schedulerEnabledOrDefault() {
        return schedulerEnabled != null && schedulerEnabled;
    }

    public int legacyGraceDaysOrDefault() {
        return legacyGraceDays != null ? legacyGraceDays : 60;
    }

    public int dunningGraceDaysOrDefault() {
        return dunningGraceDays != null ? dunningGraceDays : 5;
    }

    /**
     * Vrai si les identifiants de Price Stripe sont renseignés. Faux en
     * développement et en test, où le dashboard Stripe n'est pas configuré :
     * l'application doit démarrer quand même, et c'est l'appel à
     * {@code POST /billing/checkout-session} qui échoue proprement.
     */
    public boolean stripePricesConfigured() {
        return priceMonthly != null && !priceMonthly.isBlank()
                && priceYearly != null && !priceYearly.isBlank();
    }

    /**
     * Durée de l'essai gratuit, en jours, ou {@code null} s'il n'y en a pas.
     *
     * <p>Stripe refuse un {@code trial_period_days} nul ou négatif : une valeur absente,
     * zéro ou négative signifie donc « pas d'essai », et l'appel omet simplement le champ
     * plutôt que d'envoyer une valeur que Stripe rejetterait.
     */
    public Long trialDaysOrNull() {
        return trialDays != null && trialDays > 0 ? trialDays.longValue() : null;
    }

    /**
     * Durée de l'essai gratuit réservé aux sociétés, en jours, ou {@code null} s'il n'y en a pas.
     *
     * <p>Même convention que {@link #trialDaysOrNull()} : absente, nulle ou négative signifie
     * « pas d'essai pour les sociétés », car Stripe refuse un {@code trial_period_days} non
     * positif. Une variable d'environnement posée mais vide se lie en {@code null} : les workflows
     * de déploiement lui donnent donc un repli explicite (90), pour qu'une variable GitHub oubliée
     * ne supprime pas l'essai sans que personne ne le voie.
     */
    public Long companyTrialDaysOrNull() {
        return companyTrialDays != null && companyTrialDays > 0 ? companyTrialDays.longValue() : null;
    }

    public String priceFor(BillingCycle cycle) {
        return cycle == BillingCycle.YEARLY ? priceYearly : priceMonthly;
    }
}
