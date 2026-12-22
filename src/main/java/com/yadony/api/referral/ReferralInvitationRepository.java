package com.yadony.api.referral;

import com.yadony.api.promo.PromoDiscountKind;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

public interface ReferralInvitationRepository extends JpaRepository<ReferralInvitationEntity, UUID> {

    Page<ReferralInvitationEntity> findByReferrerUserIdOrderByCreatedAtDesc(UUID referrerUserId, Pageable pageable);

    Optional<ReferralInvitationEntity> findByRefereeUserIdAndStatus(UUID refereeUserId, String status);

    /**
     * Rend la récompense disponible si l'invitation est encore {@code SIGNED_UP}, en figeant les
     * conditions en vigueur. Renvoie 1 pour l'appel qui la fait passer, 0 pour un appel concurrent ou
     * rejoué : c'est ce retour, et non la lecture préalable, qui décide de l'audit et de la notification.
     */
    @Modifying(flushAutomatically = true)
    @Query("UPDATE ReferralInvitationEntity i SET i.status = 'FIRST_DELIVERY', "
            + "i.rewardStatus = com.yadony.api.referral.ReferralRewardStatus.AVAILABLE, "
            + "i.rewardAvailableAt = :at, i.updatedAt = :at, "
            + "i.rewardWalletAmount = :walletAmount, i.rewardDiscountKind = :discountKind, "
            + "i.rewardDiscountPercent = :discountPercent, i.rewardValidityMonths = :validityMonths "
            + "WHERE i.id = :id AND i.status = 'SIGNED_UP'")
    int markRewardAvailableIfSignedUp(@Param("id") UUID id, @Param("at") LocalDateTime at,
                                      @Param("walletAmount") BigDecimal walletAmount,
                                      @Param("discountKind") PromoDiscountKind discountKind,
                                      @Param("discountPercent") int discountPercent,
                                      @Param("validityMonths") int validityMonths);

    /**
     * Premier envoi livré alors que le parrain a déjà atteint son plafond : l'invitation passe en
     * {@code FIRST_DELIVERY} / {@code CAPPED}, sans conditions figées. Même contrat de retour que
     * {@link #markRewardAvailableIfSignedUp}.
     */
    @Modifying(flushAutomatically = true)
    @Query("UPDATE ReferralInvitationEntity i SET i.status = 'FIRST_DELIVERY', "
            + "i.rewardStatus = com.yadony.api.referral.ReferralRewardStatus.CAPPED, i.updatedAt = :at "
            + "WHERE i.id = :id AND i.status = 'SIGNED_UP'")
    int markRewardCappedIfSignedUp(@Param("id") UUID id, @Param("at") LocalDateTime at);

    /** Verrou du choix de récompense : un seul choix par invitation, même en double clic. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT i FROM ReferralInvitationEntity i WHERE i.id = :id")
    Optional<ReferralInvitationEntity> findByIdForUpdate(@Param("id") UUID id);

    /** Le compte a-t-il déjà été parrainé (quel que soit l'avancement de l'invitation) ? */
    boolean existsByRefereeUserId(UUID refereeUserId);

    long countByReferrerUserId(UUID referrerUserId);

    long countByReferrerUserIdAndRefereeUserIdIsNotNull(UUID referrerUserId);

    long countByReferrerUserIdAndStatusIn(UUID referrerUserId, Collection<String> statuses);

    long countByReferrerUserIdAndRewardStatus(UUID referrerUserId, ReferralRewardStatus rewardStatus);

    /** Récompenses déjà accordées ou à choisir (le plafond de filleuls récompensés). */
    long countByReferrerUserIdAndRewardStatusIn(UUID referrerUserId, Collection<ReferralRewardStatus> rewardStatuses);

    /** Filleuls inscrits avec un code de parrainage dans l'intervalle ({@code to} exclu). */
    @Query("SELECT COUNT(i) FROM ReferralInvitationEntity i WHERE i.refereeUserId IS NOT NULL "
            + "AND i.createdAt >= :from AND i.createdAt < :to")
    long countRefereesSignedUp(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    /**
     * Filleuls dont le premier envoi a été livré dans l'intervalle ({@code to} exclu), plafonnés compris. Une
     * invitation plafonnée n'a pas de {@code rewardAvailableAt} : son passage en {@code CAPPED}, dernier
     * changement de la ligne, est daté par {@code updatedAt} ({@link #markRewardCappedIfSignedUp}).
     */
    @Query("SELECT COUNT(i) FROM ReferralInvitationEntity i WHERE i.status IN ('FIRST_DELIVERY', 'REWARDED') "
            + "AND COALESCE(i.rewardAvailableAt, i.rewardedAt, i.updatedAt) >= :from "
            + "AND COALESCE(i.rewardAvailableAt, i.rewardedAt, i.updatedAt) < :to")
    long countFirstDeliveries(@Param("from") LocalDateTime from, @Param("to") LocalDateTime to);
}
