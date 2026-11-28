package com.yadony.api.company.events;

import java.util.UUID;

/**
 * Une société perd son identité de société : raison sociale, pays et numéro effacés avec le badge GP Pro (retrait par
 * l'admin ou sortie volontaire). Jamais à la demande de suppression du compte : l'identité y reste intacte et une
 * réactivation la retrouve telle quelle.
 */
public record CompanyStatusLostEvent(UUID companyId) {
}
