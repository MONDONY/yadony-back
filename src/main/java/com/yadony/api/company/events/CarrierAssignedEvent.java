package com.yadony.api.company.events;

import java.util.UUID;

/** Une société a associé un porteur (membre de son équipe) à l'un de ses trajets. */
public record CarrierAssignedEvent(UUID announcementId, UUID companyId, UUID carrierId) {}
