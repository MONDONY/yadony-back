package com.yadony.api.company.events;

import java.util.UUID;

/**
 * Une société perd son identité de société : raison sociale, pays et numéro effacés avec le badge GP Pro (retrait par
 * l'admin ou sortie volontaire). Jamais à la demande de suppression du compte : l'identité y reste intacte et une
 * réactivation la retrouve telle quelle.
 *
 * <p>{@code releaseHold} : seul un retrait décidé par l'admin lève le gel des versements « justificatif manquant »
 * ({@code true}). Une sortie volontaire ({@code false}) le conserve : sinon quitter GP Pro en un clic débloquerait
 * les versements d'une société qui n'a jamais prouvé son existence ; seul un admin peut alors lever le gel. Tous
 * les autres écouteurs (justificatifs retirés, notifications, liens dormants) s'exécutent dans les deux cas.
 */
public record CompanyStatusLostEvent(UUID companyId, boolean releaseHold) {

    /** Levée du gel « justificatif manquant » : l'admin a décidé (retrait). */
    public CompanyStatusLostEvent(UUID companyId) {
        this(companyId, true);
    }
}
