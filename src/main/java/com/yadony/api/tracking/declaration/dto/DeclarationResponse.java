package com.yadony.api.tracking.declaration.dto;

import com.yadony.api.tracking.declaration.HandoverDeclarationEntity;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * État d'une déclaration après une action. {@code autoConfirmAt} (UTC) n'est renseigné que pour une livraison
 * déclarée, en attente de validation.
 */
public record DeclarationResponse(UUID id, UUID bidId, String stage, String status, LocalDateTime autoConfirmAt) {

    public static DeclarationResponse from(HandoverDeclarationEntity d) {
        return new DeclarationResponse(d.getId(), d.getBidId(), d.getStage().name(), d.getStatus().name(),
                d.getAutoConfirmAt());
    }
}
