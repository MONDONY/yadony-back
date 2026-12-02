package com.yadony.api.company.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

/** Un lien d'invitation actif, côté société. Jamais le jeton ni l'URL : ils ne sont donnés qu'à la création. */
public record ActiveInviteLinkResponse(UUID id, String role, UUID storeId, String storeName, OffsetDateTime createdAt,
                                       OffsetDateTime expiresAt) {}
