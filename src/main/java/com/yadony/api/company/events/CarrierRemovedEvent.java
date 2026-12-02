package com.yadony.api.company.events;

import java.util.UUID;

/**
 * Un porteur ne porte plus ce trajet (retiré, remplacé, ou détaché à son départ de l'équipe).
 *
 * @param replaced      {@code true} quand un autre porteur prend aussitôt sa place (événement d'assignation à suivre)
 * @param notifyCarrier {@code false} pour les tronçons suivants d'un trajet multi-étapes retiré dans la même
 *                      transaction : le porteur ne reçoit qu'un seul push par trajet
 */
public record CarrierRemovedEvent(UUID announcementId, UUID companyId, UUID carrierId, boolean replaced,
                                  boolean notifyCarrier) {

    public CarrierRemovedEvent(UUID announcementId, UUID companyId, UUID carrierId, boolean replaced) {
        this(announcementId, companyId, carrierId, replaced, true);
    }

    public CarrierRemovedEvent(UUID announcementId, UUID companyId, UUID carrierId) {
        this(announcementId, companyId, carrierId, false, true);
    }
}
