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

    long countByCompanyIdAndUsedAtIsNullAndRevokedAtIsNullAndExpiresAtAfter(UUID companyId, OffsetDateTime now);

    List<InviteLinkEntity> findByCompanyIdAndUsedAtIsNullAndRevokedAtIsNullAndExpiresAtAfterOrderByCreatedAtDesc(
            UUID companyId, OffsetDateTime now);

    List<InviteLinkEntity> findByStoreIdAndUsedAtIsNullAndRevokedAtIsNull(UUID storeId);
}
