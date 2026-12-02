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

    /**
     * Types qui peuvent se reproduire sur un même colis (V408) : un nouveau démenti ou une nouvelle escalade ouvre un
     * litige neuf, le précédent (tranché ou retiré) reste intact. Au plus un litige non résolu par colis et par type.
     */
    private static final Set<String> RENEWABLE_TYPES = Set.of(
            HANDOVER_DENIED, DELIVERY_DENIED_CONTESTED, HANDOVER_UNCONFIRMED, DELIVERY_UNCONFIRMED);

    /** Litiges de la livraison ouverts par une déclaration (contestation d'un démenti, silence à 48 h). */
    public static final Set<String> DELIVERY_DECLARATION_TYPES = Set.of(
            DELIVERY_DENIED_CONTESTED, DELIVERY_UNCONFIRMED);

    /** Préfixe des litiges ouverts par l'administration ({@code ADMIN_<motif>}). */
    public static final String ADMIN_PREFIX = "ADMIN_";

    public static final String STATUS_OPEN = "OPEN";
    public static final String STATUS_RESOLVED = "RESOLVED";

    // Types de résolution ({@code resolution_type}) des litiges de déclaration.
    /** Une partie a retiré sa position (déclaration retirée, démenti corrigé, preuve arrivée ensuite). */
    public static final String RESOLUTION_WITHDRAWN_BY_PARTY = "WITHDRAWN_BY_PARTY";
    /** Décision de l'admin sur le colis : remis au voyageur (aucun argent ne bouge). */
    public static final String RESOLUTION_PARCEL_HANDED_OVER = "PARCEL_HANDED_OVER";
    /** Décision de l'admin sur le colis : livré (versement du voyageur). */
    public static final String RESOLUTION_PARCEL_DELIVERED = "PARCEL_DELIVERED";
    /** Décision de l'admin sur le colis : jamais remis (annulation et remboursement). */
    public static final String RESOLUTION_PARCEL_NOT_HANDED_OVER = "PARCEL_NOT_HANDED_OVER";

    /**
     * Résolutions qui ne décident pas de l'argent du colis : un litige ainsi résolu ne bloque pas le versement
     * « colis non réclamé ». Toute autre résolution (livré, jamais remis, partage, remboursement, fonds de
     * garantie…) le bloque : l'argent a été tranché par l'admin.
     */
    public static final Set<String> RESOLUTIONS_WITHOUT_MONEY_DECISION = Set.of(
            RESOLUTION_WITHDRAWN_BY_PARTY, RESOLUTION_PARCEL_HANDED_OVER);

    /** Résolutions issues de la décision de l'admin sur le colis ({@code /parcel-decision}). */
    public static final Set<String> PARCEL_DECISION_RESOLUTIONS = Set.of(
            RESOLUTION_PARCEL_HANDED_OVER, RESOLUTION_PARCEL_DELIVERED, RESOLUTION_PARCEL_NOT_HANDED_OVER);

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

    /** Un nouveau démenti ou une nouvelle escalade de ce type ouvre un litige neuf ({@code RENEWABLE_TYPES}). */
    public static boolean isRenewable(String type) {
        return type != null && RENEWABLE_TYPES.contains(type);
    }

    /**
     * Le litige permet à l'admin de décider du colis (livré, remis, rendu à l'expéditeur) : vrai
     * pour les cinq types de déclaration, dont l'objet est justement de savoir où est le colis.
     */
    public static boolean allowsParcelDecision(String type) {
        return isDeclarationType(type);
    }
}
