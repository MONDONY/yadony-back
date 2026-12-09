package com.yadony.api.requests.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Réponse de {@code GET /package-requests/authors/search} : auteurs de demandes d'envoi trouvés par leur nom (mode
 * « Je voyage » de la recherche).
 *
 * <p>Un résultat n'expose rien de plus qu'une carte de demande : prénom et initiale du nom, identifiant public, photo,
 * note, identité vérifiée et jusqu'à {@value #MAX_OPEN_REQUESTS} demandes ouvertes (l'app ouvre celle qui est
 * touchée). Jamais le nom complet, le téléphone ni l'e-mail.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record PackageRequestAuthorSearchResponse(List<Result> results) {

    /** Demandes ouvertes listées par auteur, par date souhaitée (sans date en dernier). */
    public static final int MAX_OPEN_REQUESTS = 5;

    public static PackageRequestAuthorSearchResponse empty() {
        return new PackageRequestAuthorSearchResponse(List.of());
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Result(
            UUID userId,
            String displayName,
            String username,
            String avatarUrl,
            BigDecimal rating,
            int ratingCount,
            boolean kycVerified,
            int openRequestCount,
            List<OpenRequest> openRequests) {
    }

    /** Une demande d'envoi ouverte de l'auteur ; {@code desiredDate} nulle pour une date flexible. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record OpenRequest(UUID id, String departureCity, String arrivalCity, LocalDate desiredDate) {
    }
}
