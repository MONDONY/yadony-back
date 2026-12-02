package com.yadony.api.company.events;

import java.util.UUID;

/**
 * Une société a associé un porteur (membre de son équipe) à l'un de ses trajets.
 *
 * @param previousCarrierId porteur remplacé, {@code null} si le trajet n'en avait pas
 * @param notifyCarrier     {@code false} pour les tronçons suivants d'un trajet multi-étapes créé en une requête :
 *                          le porteur ne reçoit qu'un seul push par trajet
 */
public record CarrierAssignedEvent(UUID announcementId, UUID companyId, UUID carrierId, UUID previousCarrierId,
                                   boolean notifyCarrier) {

    public CarrierAssignedEvent(UUID announcementId, UUID companyId, UUID carrierId) {
        this(announcementId, companyId, carrierId, null, true);
    }
}
