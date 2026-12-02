package com.yadony.api.company;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface InviteLinkRepository extends JpaRepository<InviteLinkEntity, UUID> {

    Optional<InviteLinkEntity> findByTokenHash(String tokenHash);

    /**
     * Verrou exclusif de la ligne du lien, tenu jusqu'à la fin de la transaction, par un UPDATE neutre : même verrou
     * de ligne qu'un {@code SELECT … FOR UPDATE} sous Postgres, et exécutable sous H2 (qui refuse le
     * {@code FOR NO KEY UPDATE} produit pour {@code PESSIMISTIC_WRITE}, cf. {@code UserRepository#lockForUpdate}).
     * Deux acceptations simultanées passent l'une après l'autre ; la seconde relit la ligne déjà consommée.
     *
     * @return 1 si un lien porte cette empreinte, 0 sinon
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE InviteLinkEntity l SET l.tokenHash = l.tokenHash WHERE l.tokenHash = :tokenHash")
    int lockByTokenHash(@Param("tokenHash") String tokenHash);

    /** Le lien de cette empreinte, verrouillé ({@link #lockByTokenHash}) puis relu depuis la base. */
    default Optional<InviteLinkEntity> findByTokenHashForUpdate(String tokenHash) {
        if (lockByTokenHash(tokenHash) == 0) {
            return Optional.empty();
        }
        return findByTokenHash(tokenHash);
    }

    Optional<InviteLinkEntity> findByIdAndCompanyId(UUID id, UUID companyId);

    /**
     * Révocation conditionnelle et atomique : seulement un lien de cette société encore ouvert (ni utilisé ni
     * révoqué). Jamais lire-puis-écrire l'entité : sans {@code @Version}, Hibernate réécrirait toutes les colonnes et
     * remettrait à NULL {@code used_at}/{@code used_by} d'une acceptation validée entre-temps. Sous Postgres, l'UPDATE
     * attend le verrou de ligne d'une acceptation en cours puis réévalue la condition.
     *
     * @return 1 si le lien vient d'être révoqué, 0 s'il ne l'était plus à révoquer
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE InviteLinkEntity l SET l.revokedAt = :now, l.updatedAt = :updatedAt "
            + "WHERE l.id = :id AND l.companyId = :companyId AND l.usedAt IS NULL AND l.revokedAt IS NULL")
    int revokeIfOpen(@Param("id") UUID id, @Param("companyId") UUID companyId, @Param("now") OffsetDateTime now,
                     @Param("updatedAt") java.time.LocalDateTime updatedAt);

    long countByCompanyIdAndUsedAtIsNullAndRevokedAtIsNullAndExpiresAtAfter(UUID companyId, OffsetDateTime now);

    List<InviteLinkEntity> findByCompanyIdAndUsedAtIsNullAndRevokedAtIsNullAndExpiresAtAfterOrderByCreatedAtDesc(
            UUID companyId, OffsetDateTime now);

    List<InviteLinkEntity> findByStoreIdAndUsedAtIsNullAndRevokedAtIsNull(UUID storeId);
}
