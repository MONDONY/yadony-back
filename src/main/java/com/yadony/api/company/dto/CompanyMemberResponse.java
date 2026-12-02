package com.yadony.api.company.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

/** Une ligne de l'équipe, côté société. {@code storeId} et {@code storeName} ne servent qu'aux magasiniers. */
public record CompanyMemberResponse(UUID id, UUID memberId, String username, String firstName, String status,
                                    OffsetDateTime invitedAt, OffsetDateTime respondedAt, String role, UUID storeId,
                                    String storeName) {}
