package com.yadony.api.company.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

/** Une invitation reçue par un voyageur. */
public record InvitationResponse(UUID id, UUID companyId, String companyName, String status,
                                 OffsetDateTime invitedAt) {}
