package com.yadony.api.promo;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PromoRedemptionRepository extends JpaRepository<PromoRedemptionEntity, UUID> {

    /** Nombre d'utilisations ACTIVES (non libérées) de ce promo code par cet utilisateur. */
    long countByPromoCodeIdAndUserIdAndReleasedAtIsNull(UUID promoCodeId, UUID userId);

    /** Idempotence : déjà racheté (et non libéré) pour ce bid ? Lu en base à chaque appel. */
    boolean existsByPromoCodeIdAndBidIdAndReleasedAtIsNull(UUID promoCodeId, UUID bidId);

    Optional<PromoRedemptionEntity> findByPromoCodeIdAndBidId(UUID promoCodeId, UUID bidId);

    /** Rachats actifs d'un bid — candidats à la libération. */
    List<PromoRedemptionEntity> findByBidIdAndReleasedAtIsNull(UUID bidId);

    /**
     * Rachats ACTIFS de codes de ces origines ({@link PromoCodeOrigin}, en texte) faits entre {@code from} inclus
     * et {@code to} exclu. Requête native : un code supprimé depuis a tout de même réduit la commission, or le
     * {@code @Where} de {@link PromoCodeEntity} l'écarterait.
     */
    @Query(value = """
            SELECT r.* FROM promo_redemptions r
            JOIN promo_codes c ON c.id = r.promo_code_id
            WHERE r.released_at IS NULL
              AND c.origin IN (:origins)
              AND r.redeemed_at >= :from AND r.redeemed_at < :to
            """, nativeQuery = true)
    List<PromoRedemptionEntity> findActiveRedemptions(@Param("origins") Collection<String> origins,
                                                      @Param("from") LocalDateTime from,
                                                      @Param("to") LocalDateTime to);

    /** Nombre de rachats que rendrait {@link #findActiveRedemptions}. */
    @Query(value = """
            SELECT COUNT(*) FROM promo_redemptions r
            JOIN promo_codes c ON c.id = r.promo_code_id
            WHERE r.released_at IS NULL
              AND c.origin IN (:origins)
              AND r.redeemed_at >= :from AND r.redeemed_at < :to
            """, nativeQuery = true)
    long countActiveRedemptions(@Param("origins") Collection<String> origins, @Param("from") LocalDateTime from,
                                @Param("to") LocalDateTime to);

    /**
     * Libération conditionnelle : n'écrit que si la ligne est encore active. Renvoie 1 pour
     * l'appel qui libère, 0 pour tout appel concurrent ou rejoué — c'est ce retour, et non une
     * lecture préalable, qui décide du décrément de {@code redeemed_count}.
     */
    @Modifying(flushAutomatically = true)
    @Query("UPDATE PromoRedemptionEntity r SET r.releasedAt = :at, r.releaseReason = :reason "
            + "WHERE r.id = :id AND r.releasedAt IS NULL")
    int markReleasedIfActive(@Param("id") UUID id, @Param("at") OffsetDateTime at,
                             @Param("reason") String reason);

    /**
     * Rail de paiement d'un bid ({@code bids.payment_method}), lu directement : le paquet
     * {@code promo} n'injecte aucun service ni repository d'un autre paquet. Vide si le bid
     * n'existe pas.
     */
    @Query(value = "SELECT b.payment_method FROM bids b WHERE b.id = :bidId", nativeQuery = true)
    Optional<String> findBidPaymentMethod(@Param("bidId") UUID bidId);

    /**
     * Ce code est déjà rattaché à ce bid ({@code bids.promo_code_id}, écrit par le serveur seul quand il a pris le
     * code dans un prix), qu'un rachat soit écrit ou non.
     */
    @Query(value = "SELECT COUNT(*) > 0 FROM bids b WHERE b.id = :bidId AND b.promo_code_id = :promoCodeId",
            nativeQuery = true)
    boolean isAttachedToBid(@Param("promoCodeId") UUID promoCodeId, @Param("bidId") UUID bidId);

    /**
     * Ce code est rattaché à un bid qui peut encore servir sa remise : ni livré, ni annulé, ni refusé, ni expiré.
     * Vrai aussi sans rachat écrit (colis espèces en attente d'un nouvel essai).
     */
    @Query(value = """
            SELECT COUNT(*) > 0 FROM bids b
            WHERE b.promo_code_id = :promoCodeId AND b.deleted_at IS NULL
              AND b.status NOT IN ('COMPLETED', 'CANCELLED', 'REJECTED', 'EXPIRED', 'NO_SHOW', 'PARCEL_REFUSED',
                                   'NEGOTIATION_CLOSED')
            """, nativeQuery = true)
    boolean isAttachedToUnfinishedBid(@Param("promoCodeId") UUID promoCodeId);

    /** Bid(s) matérialisé(s) depuis un fil de négociation ({@code bids.linked_negotiation_thread_id}). */
    @Query(value = "SELECT b.id FROM bids b WHERE b.linked_negotiation_thread_id = :threadId", nativeQuery = true)
    List<UUID> findBidIdsByNegotiationThreadId(@Param("threadId") UUID threadId);
}
