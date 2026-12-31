package com.yadony.api.smsotp;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

public interface SmsOtpRepository extends JpaRepository<SmsOtpEntity, UUID> {

    @Query("SELECT COUNT(s) FROM SmsOtpEntity s WHERE s.phoneNumber = :phone AND s.createdAt > :since")
    long countByPhoneSince(@Param("phone") String phone, @Param("since") LocalDateTime since);

    Optional<SmsOtpEntity> findTopByPhoneNumberAndUsedAtIsNullOrderByCreatedAtDesc(String phone);

    /**
     * Somme des essais de vérification sur tous les tokens récents d'un numéro.
     * Le budget anti-brute-force doit survivre aux renvois de code : compter par
     * token permettrait 5 essais frais à chaque POST /send.
     */
    @Query("SELECT COALESCE(SUM(s.attempts), 0) FROM SmsOtpEntity s WHERE s.phoneNumber = :phone AND s.createdAt > :since")
    long sumAttemptsByPhoneSince(@Param("phone") String phone, @Param("since") LocalDateTime since);

    /**
     * Compte un essai raté, dans sa propre transaction. La vérification lève juste après
     * pour refuser le code : dans la transaction de l'appelant, cette exception annulait
     * l'incrément et le budget d'essais ne bougeait jamais (code à 6 chiffres devinable
     * sans limite). L'incrément en SQL évite aussi de perdre un essai entre deux
     * vérifications simultanées.
     */
    @Modifying
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    @Query("UPDATE SmsOtpEntity s SET s.attempts = s.attempts + 1 WHERE s.id = :id")
    int incrementAttempts(@Param("id") UUID id);

    /** Envois tous numéros confondus sur ce canal : chacun a son budget global (coût, réputation d'envoi). */
    @Query("SELECT COUNT(s) FROM SmsOtpEntity s WHERE s.channel = :channel AND s.createdAt > :since")
    long countByChannelSince(@Param("channel") CodeChannel channel, @Param("since") LocalDateTime since);

    /**
     * Numéros différents, hors {@code phone}, qui commencent par {@code prefix} (« +225 ») et ont
     * reçu un code depuis {@code since} sans en valider aucun. Un afflux de vrais inscrits valide
     * ses codes et n'y compte pas ; un pompage de SMS n'en valide jamais. Le demandeur est exclu :
     * son propre renvoi ne doit pas le bloquer.
     */
    @Query("""
            SELECT COUNT(DISTINCT s.phoneNumber) FROM SmsOtpEntity s
            WHERE s.phoneNumber LIKE CONCAT(:prefix, '%') AND s.phoneNumber <> :phone
              AND s.createdAt > :since
              AND NOT EXISTS (SELECT 1 FROM SmsOtpEntity v
                              WHERE v.phoneNumber = s.phoneNumber AND v.usedAt > :since)
            """)
    long countOtherUnverifiedNumbersSince(@Param("prefix") String prefix, @Param("phone") String phone,
                                          @Param("since") LocalDateTime since);

    /**
     * Invalide les codes encore actifs : à l'envoi d'un nouveau code (seul le dernier
     * reste valable) et après une vérification réussie (sinon le code précédent,
     * toujours dans sa validité, redevenait le « dernier non utilisé »).
     *
     * <p>Par expiration et non par {@code usedAt} : {@code usedAt} ne marque ainsi
     * qu'une connexion réussie, ce que compte la limite de connexions.
     */
    @Modifying
    @Query("UPDATE SmsOtpEntity s SET s.expiresAt = :now WHERE s.phoneNumber = :phone AND s.usedAt IS NULL AND s.expiresAt > :now")
    int invalidateActive(@Param("phone") String phone, @Param("now") LocalDateTime now);

    /** Connexions réussies par ce numéro depuis {@code since} (codes consommés). */
    @Query("SELECT COUNT(s) FROM SmsOtpEntity s WHERE s.phoneNumber = :phone AND s.usedAt > :since")
    long countSuccessfulSince(@Param("phone") String phone, @Param("since") LocalDateTime since);

    boolean existsByProviderMessageId(String providerMessageId);

    /** Enregistre l'avis de Meta, sauf si l'état en place est déjà plus avancé que {@code replaceable}. */
    @Modifying
    @Transactional
    @Query("""
            UPDATE SmsOtpEntity s SET s.deliveryStatus = :status, s.deliveryErrorCode = :errorCode
            WHERE s.providerMessageId = :messageId
              AND (s.deliveryStatus IS NULL OR s.deliveryStatus IN :replaceable)
            """)
    int recordDelivery(@Param("messageId") String messageId, @Param("status") CodeDeliveryStatus status,
                       @Param("errorCode") Integer errorCode,
                       @Param("replaceable") Collection<CodeDeliveryStatus> replaceable);
}
