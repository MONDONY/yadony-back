package com.yadony.api.shopping;

/**
 * Le compte appelant a-t-il accès au shopping ? Port de {@link ShoppingGateAdapter} (seul appelant, par
 * {@code ShoppingGate.requireEnabledFor}), implémenté par {@link PosthogShoppingAccountGate} : filtre éteint, tout
 * compte ; allumé, seuls les comptes du drapeau PostHog {@code shopping-achat-en-ligne}. Ne lève jamais : un doute est
 * un refus.
 */
interface ShoppingAccountGate {

    /**
     * @param firebaseUid UID Firebase du compte appelant (le {@code distinct_id} de PostHog) ; nul ou vide = refusé
     *                    quand le filtre est allumé
     */
    boolean allows(String firebaseUid);
}
