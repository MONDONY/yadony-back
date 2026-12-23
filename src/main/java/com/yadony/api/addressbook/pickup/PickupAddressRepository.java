package com.yadony.api.addressbook.pickup;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PickupAddressRepository extends JpaRepository<PickupAddressEntity, UUID> {

    List<PickupAddressEntity> findByUserIdOrderByIsDefaultDescUpdatedAtDesc(UUID userId);

    Optional<PickupAddressEntity> findByUserIdAndId(UUID userId, UUID id);

    @Query("SELECT p FROM PickupAddressEntity p WHERE p.userId = :userId AND p.isDefault = true")
    Optional<PickupAddressEntity> findDefaultByUserId(@Param("userId") UUID userId);

    /**
     * RGPD, compte supprimé : vide toutes ses adresses, déjà retirées comprises (requête native : le filtre
     * {@code deleted_at} de l'entité ne s'y applique pas), et retire celles qui restaient. Les colonnes obligatoires
     * deviennent vides ; le pays, seul, ne désigne personne. Rend le nombre d'adresses effacées.
     */
    @Modifying
    @Query(value = """
            UPDATE pickup_addresses
            SET label = '', street = '', postal_code = '', city = '', floor_apartment = NULL, instructions = NULL,
                latitude = NULL, longitude = NULL, is_default = FALSE, updated_at = :now,
                deleted_at = COALESCE(deleted_at, :now)
            WHERE user_id = :userId AND (deleted_at IS NULL OR street <> '')
            """, nativeQuery = true)
    int eraseByUserId(@Param("userId") UUID userId, @Param("now") LocalDateTime now);

    /** Même effacement, pour tous les comptes déjà supprimés. */
    @Modifying
    @Query(value = """
            UPDATE pickup_addresses
            SET label = '', street = '', postal_code = '', city = '', floor_apartment = NULL, instructions = NULL,
                latitude = NULL, longitude = NULL, is_default = FALSE, updated_at = :now,
                deleted_at = COALESCE(deleted_at, :now)
            WHERE (deleted_at IS NULL OR street <> '')
              AND user_id IN (SELECT u.id FROM users u WHERE u.deleted_at IS NOT NULL)
            """, nativeQuery = true)
    int eraseOfDeletedUsers(@Param("now") LocalDateTime now);
}
