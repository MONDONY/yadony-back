package com.yadony.api.admin.dto;

import java.time.LocalDateTime;
import java.util.UUID;

/** Déclaration de remise ou de livraison du colis d'un litige, sans photo ni donnée personnelle. */
public record AdminDisputeDeclarationResponse(
    UUID id, String stage, String declaredBy, String status, String disputeType,
    LocalDateTime createdAt, LocalDateTime respondedAt, LocalDateTime autoConfirmAt
) {}
