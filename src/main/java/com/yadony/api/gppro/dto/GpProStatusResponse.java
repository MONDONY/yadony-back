package com.yadony.api.gppro.dto;

import com.yadony.api.gppro.CompanyProofState;
import com.yadony.api.gppro.GpProDocumentType;
import com.yadony.api.gppro.GpProTravelFrequency;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * {@code state} : NONE, AWAITING_KYC, PENDING, ACTIVE, REJECTED ou REVOKED.
 *
 * <p>{@code documents} liste les justificatifs non purgés de la demande ouverte (vide sinon) :
 * identifiant et type seulement, jamais d'URL ni de clé de stockage.
 *
 * <p>{@code companyProofState} (facultatif, en dernier) : où en est le justificatif de société exigé avant le premier
 * versement ({@link CompanyProofState}). Nul quand il n'est pas calculé ; une ancienne app l'ignore.
 */
public record GpProStatusResponse(String state, GpProTravelFrequency travelFrequency, String commercialName,
                                  int documentCount, String reason, LocalDateTime decidedAt,
                                  List<Document> documents, CompanyProofState companyProofState) {

    public record Document(UUID id, GpProDocumentType type) {
    }

    /** Sans état du justificatif de société. */
    public GpProStatusResponse(String state, GpProTravelFrequency travelFrequency, String commercialName,
                               int documentCount, String reason, LocalDateTime decidedAt,
                               List<Document> documents) {
        this(state, travelFrequency, commercialName, documentCount, reason, decidedAt, documents, null);
    }

    /** Sans justificatifs listés. */
    public GpProStatusResponse(String state, GpProTravelFrequency travelFrequency, String commercialName,
                               int documentCount, String reason, LocalDateTime decidedAt) {
        this(state, travelFrequency, commercialName, documentCount, reason, decidedAt, List.of(), null);
    }

    public GpProStatusResponse withCompanyProofState(CompanyProofState companyProofState) {
        return new GpProStatusResponse(state, travelFrequency, commercialName, documentCount, reason, decidedAt,
                documents, companyProofState);
    }
}
