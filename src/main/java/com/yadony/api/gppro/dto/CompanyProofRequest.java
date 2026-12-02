package com.yadony.api.gppro.dto;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

/**
 * Dépôt d'un justificatif de société : un numéro d'entreprise (SIRET en France, numéro local ailleurs), des
 * documents téléversés par {@code POST /gp-pro/documents} (type {@code COMPANY_PROOF}), ou les deux. Ni l'un ni
 * l'autre : 422 {@code company-proof-empty}. Un numéro vide ou blanc vaut absent. Le numéro est chiffré au repos et
 * n'apparaît dans aucun audit, journal, message d'erreur ni notification.
 */
public record CompanyProofRequest(
        @Pattern(regexp = "^(\\s*|[A-Za-z0-9][A-Za-z0-9 ./-]{3,39})$") String businessRegistrationNumber,
        @Size(max = 4) List<UUID> documentIds) {
}
