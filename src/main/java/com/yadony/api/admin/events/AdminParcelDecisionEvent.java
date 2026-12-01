package com.yadony.api.admin.events;

import com.yadony.api.matching.BidStatus;

import java.util.List;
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

    /** Les trois décisions, dans l'ordre d'affichage. */
    public static final List<String> DECISIONS = List.of(HANDED_OVER, DELIVERED, NOT_HANDED_OVER);

    /**
     * Source de vérité de la compatibilité décision / statut du colis : remis et jamais remis sur un colis
     * {@code ACCEPTED} seulement, livré sur un colis en route ({@link BidStatus#EN_ROUTE}) seulement. Utilisée par
     * l'écouteur qui applique la décision et par la fiche litige de l'admin. Hors statut : le trajet doit en plus
     * être parti pour {@code DELIVERED}, ce que le statut seul ne dit pas.
     */
    public static boolean isCompatible(String decision, BidStatus bidStatus) {
        if (decision == null || bidStatus == null) {
            return false;
        }
        return switch (decision) {
            case HANDED_OVER, NOT_HANDED_OVER -> bidStatus == BidStatus.ACCEPTED;
            case DELIVERED -> BidStatus.EN_ROUTE.contains(bidStatus);
            default -> false;
        };
    }

    /** Décisions compatibles avec ce statut de colis, dans l'ordre de {@link #DECISIONS}. */
    public static List<String> compatibleWith(BidStatus bidStatus) {
        return DECISIONS.stream().filter(d -> isCompatible(d, bidStatus)).toList();
    }
}
