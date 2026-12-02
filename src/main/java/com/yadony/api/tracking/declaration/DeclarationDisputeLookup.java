package com.yadony.api.tracking.declaration;

import java.util.Collection;
import java.util.UUID;

/**
 * Lecture, côté {@code tracking/declaration/}, des litiges de déclaration déjà tranchés sur un colis. Implémentée par
 * {@code disputes/} : {@code tracking/} ne dépend jamais de ses services, il reçoit
 * {@code List<DeclarationDisputeLookup>} (liste vide = aucun litige connu).
 */
public interface DeclarationDisputeLookup {

    /**
     * @return vrai si un litige de l'un de ces types a été tranché par l'admin sur ce colis (résolution, partage,
     *         fonds de garantie, décision sur le colis), et non retiré par une partie. Après une telle décision, le
     *         silence de l'autre partie ne vaut plus accord : aucune validation d'office.
     */
    boolean hasAdminDecidedDispute(UUID bidId, Collection<String> types);
}
