package com.yadony.api.company.events;

import java.util.UUID;

/** Un porteur ne porte plus ce trajet (retiré, remplacé, ou détaché à son départ de l'équipe). */
public record CarrierRemovedEvent(UUID announcementId, UUID companyId, UUID carrierId) {}
