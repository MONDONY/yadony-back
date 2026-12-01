package com.yadony.api.admin.events;

import java.util.UUID;

/**
 * Un admin tranche, sur un litige de déclaration, où en est le colis : {@link #HANDED_OVER} (remis au voyageur),
 * {@link #DELIVERED} (livré) ou {@link #NOT_HANDED_OVER} (jamais remis). Publié dans la transaction de la décision
 * et écouté de façon synchrone par {@code tracking} : un refus (statut du colis incompatible, remise bloquée, trajet
 * pas parti) annule toute la décision et revient à l'admin.
 */
public record AdminParcelDecisionEvent(UUID disputeId, UUID bidId, String decision, UUID adminId) {

    public static final String HANDED_OVER = "HANDED_OVER";
    public static final String DELIVERED = "DELIVERED";
    public static final String NOT_HANDED_OVER = "NOT_HANDED_OVER";
}
