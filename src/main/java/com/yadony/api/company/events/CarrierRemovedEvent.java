package com.yadony.api.company.events;

import java.util.UUID;

/**
 * Un porteur ne porte plus ce trajet (retiré, remplacé, ou détaché à son départ de l'équipe).
 *
 * @param replaced {@code true} quand un autre porteur prend aussitôt sa place (événement d'assignation à suivre)
 */
public record CarrierRemovedEvent(UUID announcementId, UUID companyId, UUID carrierId, boolean replaced) {

    public CarrierRemovedEvent(UUID announcementId, UUID companyId, UUID carrierId) {
        this(announcementId, companyId, carrierId, false);
    }
}
