package com.yadony.api.auth;

import java.util.Optional;
import java.util.UUID;

/**
 * Affiche de couverture montrée sur le profil public d'un GP Pro. Implémenté dans {@code vitrine/}
 * ({@code PublicVitrinePosters}) ; vide sans affiche validée par l'équipe ou pour un compte qui n'est pas GP Pro.
 */
public interface PublicPosterPort {

    Optional<PublicPoster> approvedPoster(UUID userId);

    /** URL de l'image entière et bande à montrer ({@code focalY}, 0 = haut, 1 = bas). */
    record PublicPoster(String url, double focalY) {
    }
}
