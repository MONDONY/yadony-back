package com.yadony.api.matching;

import com.yadony.api.matching.dto.BidDeclarationResponse;

import java.util.List;
import java.util.UUID;

/**
 * Déclarations de remise et de livraison d'un colis, vues depuis {@code matching/} pour la fiche du colis
 * ({@code BidResponse.declarations}). Implémenté dans {@code tracking/declaration/}
 * ({@code BidDeclarationsAdapter}), même découpage que {@link BidAmendmentSummaryPort}.
 */
public interface BidDeclarationsPort {

    /** Aucune déclaration (port absent, tests unitaires). */
    BidDeclarationsPort NONE = bidId -> List.of();

    /**
     * Déclarations ouvertes ou récentes du colis, les plus récentes d'abord ; vide sans déclaration ou interrupteur
     * éteint. L'appelant a déjà vérifié que le lecteur est l'expéditeur ou le voyageur du colis.
     */
    List<BidDeclarationResponse> declarationsOf(UUID bidId);
}
