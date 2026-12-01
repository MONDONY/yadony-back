package com.yadony.api.disputes;

import java.util.Set;

/**
 * Source de vérité unique pour reconnaître le litige "départ" historique
 * (scope HANDOVER) parmi les types de litige. Utilisée par
 * {@code AdminDisputesController.resolveLinkedCancellation} (package
 * {@code admin}) et {@link DisputeOpenedEventListener#handleDisputeOpened}
 * pour éviter que les deux endroits ne redéfinissent indépendamment ce
 * prédicat (import statique cross-package OK — seule l'injection de service
 * est interdite par CLAUDE.md).
 */
public final class DisputeTypes {

    public static final String SENDER_NO_SHOW_CONTESTED = "SENDER_NO_SHOW_CONTESTED";

    // Litiges issus des déclarations de remise et de livraison (tracking/declaration).
    public static final String HANDOVER_DENIED = "HANDOVER_DENIED";
    public static final String DELIVERY_DENIED_CONTESTED = "DELIVERY_DENIED_CONTESTED";
    public static final String HANDOVER_UNCONFIRMED = "HANDOVER_UNCONFIRMED";
    public static final String DELIVERY_UNCONFIRMED = "DELIVERY_UNCONFIRMED";
    public static final String SENDER_NO_SHOW_UNCONTESTED = "SENDER_NO_SHOW_UNCONTESTED";

    private static final Set<String> DECLARATION_TYPES = Set.of(
            HANDOVER_DENIED, DELIVERY_DENIED_CONTESTED, HANDOVER_UNCONFIRMED,
            DELIVERY_UNCONFIRMED, SENDER_NO_SHOW_UNCONTESTED);

    /** Préfixe des litiges ouverts par l'administration ({@code ADMIN_<motif>}). */
    public static final String ADMIN_PREFIX = "ADMIN_";

    public static final String STATUS_OPEN = "OPEN";
    public static final String STATUS_RESOLVED = "RESOLVED";

    private DisputeTypes() {
    }

    /** Type d'un litige ouvert par l'administration pour ce motif. */
    public static String adminType(AdminDisputeReason reason) {
        return ADMIN_PREFIX + reason.name();
    }

    public static boolean isHandover(String type) {
        return SENDER_NO_SHOW_CONTESTED.equals(type);
    }

    /**
     * Le litige est lié à la déclaration d'absence de l'expéditeur (cancellation HANDOVER SENDER_NO_SHOW) :
     * contestée par l'expéditeur, ou restée sans réponse à l'échéance (litige « non contesté »). À sa résolution,
     * la déclaration restée {@code CONTESTED} est close. Distinct de {@link #isHandover}, qui n'aiguille que
     * l'ouverture du litige historique.
     */
    public static boolean linksSenderNoShowCancellation(String type) {
        return SENDER_NO_SHOW_CONTESTED.equals(type) || SENDER_NO_SHOW_UNCONTESTED.equals(type);
    }

    /** Litige ouvert par une déclaration de remise ou de livraison (les cinq types ci-dessus). */
    public static boolean isDeclarationType(String type) {
        return type != null && DECLARATION_TYPES.contains(type);
    }

    /**
     * Le litige permet à l'admin de décider du colis (livré, remis, rendu à l'expéditeur) : vrai
     * pour les cinq types de déclaration, dont l'objet est justement de savoir où est le colis.
     */
    public static boolean allowsParcelDecision(String type) {
        return isDeclarationType(type);
    }
}
