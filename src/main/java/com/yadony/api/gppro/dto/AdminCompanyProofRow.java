package com.yadony.api.gppro.dto;

import com.yadony.api.gppro.CompanyProofStatus;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Justificatif de société dans la file de revue admin : la société, le numéro déposé (en clair pour l'admin
 * seulement) et les documents non purgés (URL présignée de 15 minutes).
 */
public record AdminCompanyProofRow(
        UUID proofId,
        UUID userId,
        String displayName,
        String businessName,
        String businessCountry,
        String businessRegistrationNumber,
        CompanyProofStatus status,
        LocalDateTime createdAt,
        LocalDateTime decidedAt,
        String decisionReason,
        List<AdminGpProApplicationDetail.Doc> documents) {
}
