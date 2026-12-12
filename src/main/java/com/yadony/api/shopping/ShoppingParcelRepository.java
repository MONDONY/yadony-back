package com.yadony.api.shopping;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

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
}
