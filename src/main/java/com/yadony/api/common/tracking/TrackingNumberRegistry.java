package com.yadony.api.common.tracking;

/**
 * Port implémenté par chaque feature qui porte des numéros de suivi {@code DON-} : permet à
 * {@link TrackingNumberAllocator} d'éviter une collision entre features sans qu'elles s'injectent les unes les autres.
 */
public interface TrackingNumberRegistry {

    /** Vrai si ce numéro est déjà attribué dans cette feature. */
    boolean isTaken(String trackingNumber);
}
