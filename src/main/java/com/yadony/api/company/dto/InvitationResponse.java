package com.yadony.api.company.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

/** Une invitation reçue. {@code storeName} ne sert qu'à l'invitation d'un magasinier. */
public record InvitationResponse(UUID id, UUID companyId, String companyName, String status,
                                 OffsetDateTime invitedAt, String role, String storeName) {}
