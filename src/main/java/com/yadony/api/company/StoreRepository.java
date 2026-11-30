package com.yadony.api.company;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface StoreRepository extends JpaRepository<StoreEntity, UUID> {

    List<StoreEntity> findByCompanyIdAndStatusOrderByNameAsc(UUID companyId, StoreStatus status);

    long countByCompanyIdAndStatus(UUID companyId, StoreStatus status);

    Optional<StoreEntity> findByIdAndCompanyIdAndStatus(UUID id, UUID companyId, StoreStatus status);

    /**
     * Le magasin est-il le magasin de départ ou d'arrivée d'un trajet non terminé ? SQL natif : les colonnes
     * {@code departure_store_id} et {@code arrival_store_id} de {@code announcements} arrivent avec les magasins
     * sur le trajet ; tant qu'elles manquent, cette requête n'est pas appelable sur une vraie base.
     */
    @Query(value = """
            SELECT EXISTS (
                SELECT 1 FROM announcements a
                WHERE (a.departure_store_id = :storeId OR a.arrival_store_id = :storeId)
                  AND a.deleted_at IS NULL
                  AND a.status NOT IN ('COMPLETED', 'CANCELLED', 'REMOVED_BY_ADMIN'))
            """, nativeQuery = true)
    boolean isUsedByUnfinishedTrip(@Param("storeId") UUID storeId);
}
