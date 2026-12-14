package com.yadony.api.shopping;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface ShoppingParcelItemRepository extends JpaRepository<ShoppingParcelItemEntity, UUID> {

    /** Les articles vivants de la demande, dans l'ordre de la sélection. */
    List<ShoppingParcelItemEntity> findByBidIdOrderByPositionAsc(UUID bidId);

    /**
     * Images d'articles non encore purgées sous {@code prefix}, articles supprimés logiquement compris : native pour
     * contourner le {@code @Where} de l'entité (rapprochement R2 ↔ base).
     */
    @Query(value = "SELECT image_key FROM shopping_parcel_items WHERE image_key LIKE CONCAT(:prefix, '%') "
            + "AND image_purged_at IS NULL", nativeQuery = true)
    List<String> findImageKeysUnderIncludingDeleted(@Param("prefix") String prefix);

    /** Demandes dont un article vivant porte encore une image non purgée (candidats de la purge, ordre stable). */
    @Query("SELECT DISTINCT i.bidId FROM ShoppingParcelItemEntity i "
            + "WHERE i.imageKey IS NOT NULL AND i.imageKey <> '' AND i.imagePurgedAt IS NULL ORDER BY i.bidId")
    List<UUID> findBidIdsWithLiveImages();

    /**
     * Un article vivant d'une autre demande vivante (offre non supprimée) porte-t-il déjà cette image ? Une image ne sert
     * qu'à une demande vivante : sa purge, à la fin de l'une, effacerait l'image que l'autre affiche.
     */
    @Query("SELECT COUNT(i) > 0 FROM ShoppingParcelItemEntity i, BidEntity b "
            + "WHERE b.id = i.bidId AND i.imageKey = :key AND i.bidId <> :bidId "
            + "AND i.deletedAt IS NULL AND b.deletedAt IS NULL")
    boolean existsLiveImageOnOtherBid(@Param("key") String key, @Param("bidId") UUID bidId);

    /**
     * Un article d'une autre demande porte-t-il encore cette image, non purgée ? Cas d'une image reprise après un
     * paiement abandonné : l'objet R2 reste à l'autre demande, la ligne purgée ici est seulement marquée.
     */
    @Query("SELECT COUNT(i) > 0 FROM ShoppingParcelItemEntity i WHERE i.imageKey = :key AND i.bidId <> :bidId "
            + "AND i.imagePurgedAt IS NULL")
    boolean existsUnpurgedImageOnOtherBid(@Param("key") String key, @Param("bidId") UUID bidId);
}
