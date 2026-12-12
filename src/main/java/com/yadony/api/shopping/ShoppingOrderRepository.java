package com.yadony.api.shopping;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface ShoppingOrderRepository extends JpaRepository<ShoppingOrderEntity, UUID> {

    /** Les commandes de l'offre, de la plus ancienne à la plus récente. */
    List<ShoppingOrderEntity> findByBidIdOrderByCreatedAtAsc(UUID bidId);

    /** Captures de commande non encore purgées sous {@code prefix}, commandes supprimées logiquement comprises. */
    @Query(value = "SELECT capture_key FROM shopping_orders WHERE capture_key LIKE CONCAT(:prefix, '%') "
            + "AND capture_purged_at IS NULL", nativeQuery = true)
    List<String> findCaptureKeysUnderIncludingDeleted(@Param("prefix") String prefix);
}
