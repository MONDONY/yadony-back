package com.yadony.api.tracking;

import com.yadony.api.tracking.declaration.DeclarationStage;

import java.util.UUID;

/**
 * Lecture, côté {@code tracking/}, d'un signalement d'absence (no-show) encore ouvert sur un colis.
 * Implémentée par {@code cancellation/} : {@code tracking/} ne dépend jamais de ses services, il
 * reçoit {@code List<AbsenceReportLookup>} (liste vide = aucun signalement).
 */
public interface AbsenceReportLookup {

    /**
     * @return vrai si un signalement d'absence de cette étape est ouvert sur le colis : une
     *         déclaration de remise ou de livraison est alors refusée.
     */
    boolean hasOpenAbsenceReport(UUID bidId, DeclarationStage stage);
}
