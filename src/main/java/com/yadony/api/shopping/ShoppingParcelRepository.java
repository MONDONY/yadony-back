package com.yadony.api.shopping;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ShoppingParcelRepository extends JpaRepository<ShoppingParcelEntity, UUID> {

    /** Le colis d'achat en ligne de l'offre (au plus un vivant). */
    Optional<ShoppingParcelEntity> findByBidId(UUID bidId);

    /**
     * Listes de clés de photos de réception (séparées par des virgules) non encore purgées, colis supprimés
     * logiquement compris : native pour contourner le {@code @Where} de l'entité. Le tri par préfixe se fait côté appelant.
     */
    @Query(value = "SELECT received_photo_keys FROM shopping_parcels WHERE received_photo_keys IS NOT NULL "
            + "AND photos_purged_at IS NULL", nativeQuery = true)
    List<String> findReceivedPhotoKeyListsIncludingDeleted();

    /**
     * Pose {@code address_revealed_at} si la fiche n'a pas encore été révélée à l'expéditeur : 1 pour le seul appel qui
     * l'a posé, 0 pour tous les autres, y compris deux lectures simultanées (la base arbitre). Mise à jour en bloc :
     * elle ne touche ni le contexte de persistance ni {@code updated_at}, et ne se redéclenche jamais.
     */
    @Modifying
    @Query("UPDATE ShoppingParcelEntity p SET p.addressRevealedAt = :at "
            + "WHERE p.id = :id AND p.addressRevealedAt IS NULL")
    int markAddressRevealed(@Param("id") UUID id, @Param("at") LocalDateTime at);
}
