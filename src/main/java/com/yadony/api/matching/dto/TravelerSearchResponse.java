package com.yadony.api.matching.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Réponse de {@code GET /travelers/search} : voyageurs trouvés par leur nom depuis le champ unique de la recherche.
 *
 * <p>Un résultat n'expose rien de plus qu'une carte de trajet : prénom et initiale du nom, identifiant public, photo,
 * note, nombre de trajets ouverts, badges, prochain départ et jusqu'à {@value #MAX_OPEN_TRIPS} trajets ouverts (l'app
 * ouvre celui qui est touché). Jamais le nom complet, le téléphone ni l'e-mail.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record TravelerSearchResponse(List<Result> results) {

    /** Trajets ouverts listés par voyageur, les plus proches d'abord. */
    public static final int MAX_OPEN_TRIPS = 5;

    public static TravelerSearchResponse empty() {
        return new TravelerSearchResponse(List.of());
    }

    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record Result(
            UUID travelerId,
            String displayName,
            String username,
            String avatarUrl,
            BigDecimal rating,
            int ratingCount,
            int openTripCount,
            boolean gpPro,
            boolean kycVerified,
            NextRoute nextRoute,
            List<OpenTrip> openTrips) {
    }

    /** Prochain départ ouvert du voyageur (le premier de {@code openTrips}). */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record NextRoute(String departureCity, String arrivalCity, LocalDate departureDate) {
    }

    /** Un trajet ouvert du voyageur. */
    @JsonInclude(JsonInclude.Include.ALWAYS)
    public record OpenTrip(UUID id, String departureCity, String arrivalCity, LocalDate departureDate) {
    }
}
