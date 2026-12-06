package com.yadony.api.externalparcels;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ExternalParcelRepository extends JpaRepository<ExternalParcelEntity, UUID> {

    /**
     * Verrou exclusif de la ligne du colis, tenu jusqu'à la fin de la transaction, par un UPDATE neutre : même verrou
     * de ligne qu'un {@code SELECT … FOR UPDATE} sous Postgres, et exécutable sous H2 (qui refuse le
     * {@code FOR NO KEY UPDATE} produit pour {@code PESSIMISTIC_WRITE}, cf. {@code InviteLinkRepository}). Deux
     * changements d'étape simultanés passent l'un après l'autre ; le second relit la ligne à jour.
     *
     * @return 1 si le colis existe (et n'est pas supprimé), 0 sinon
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE ExternalParcelEntity p SET p.publicTokenHash = p.publicTokenHash WHERE p.id = :id")
    int lockById(@Param("id") UUID id);

    /** Le colis, verrouillé ({@link #lockById}) puis relu depuis la base (changements d'étape, anonymisation). */
    default Optional<ExternalParcelEntity> findByIdForUpdate(UUID id) {
        if (lockById(id) == 0) {
            return Optional.empty();
        }
        return findById(id);
    }

    /** Colis du trajet qui ne sont pas dans cet état (plafond par trajet : tout sauf CANCELLED). */
    long countByAnnouncementIdAndStatusNot(UUID announcementId, ExternalParcelStatus status);

    /** Kilos des colis du trajet qui ne sont dans aucun de ces états (compteurs de la fiche du trajet). */
    @Query("SELECT p.weightKg FROM ExternalParcelEntity p "
            + "WHERE p.announcementId = :announcementId AND p.status NOT IN :statuses")
    List<java.math.BigDecimal> findWeightsByAnnouncementIdAndStatusNotIn(
            @Param("announcementId") UUID announcementId,
            @Param("statuses") Collection<ExternalParcelStatus> statuses);

    /** Tous les colis du trajet, le plus récent d'abord (liste de l'équipe). */
    List<ExternalParcelEntity> findByAnnouncementIdOrderByCreatedAtDesc(UUID announcementId);

    /**
     * Colis du trajet dans cet état, par identifiant croissant : les lots (arrivée du trajet, remise au voyageur) les
     * verrouillent dans cet ordre, toujours le même, pour que deux lots simultanés ne s'attendent pas en croix.
     */
    List<ExternalParcelEntity> findByAnnouncementIdAndStatusOrderByIdAsc(UUID announcementId,
                                                                          ExternalParcelStatus status);

    boolean existsByAnnouncementIdAndStatusIn(UUID announcementId, Collection<ExternalParcelStatus> statuses);

    Optional<ExternalParcelEntity> findByPublicTokenHash(String publicTokenHash);

    Optional<ExternalParcelEntity> findByTrackingNumber(String trackingNumber);

    boolean existsByTrackingNumber(String trackingNumber);

    /**
     * Colis à rattacher côté expéditeur : clé du numéro égale, côté encore libre, colis ni clos ni anonymisé, créé
     * depuis {@code since}. Identifiants par ordre croissant : l'ordre unique des verrous ({@code findByIdForUpdate}).
     */
    @Query("SELECT p.id FROM ExternalParcelEntity p WHERE p.senderPhoneKey = :key AND p.senderUserId IS NULL "
            + "AND p.anonymizedAt IS NULL AND p.status NOT IN :closed AND p.createdAt >= :since ORDER BY p.id")
    List<UUID> findLinkableAsSender(@Param("key") String key, @Param("closed") Collection<ExternalParcelStatus> closed,
                                    @Param("since") LocalDateTime since);

    /** Même chose côté destinataire. */
    @Query("SELECT p.id FROM ExternalParcelEntity p WHERE p.recipientPhoneKey = :key AND p.recipientUserId IS NULL "
            + "AND p.anonymizedAt IS NULL AND p.status NOT IN :closed AND p.createdAt >= :since ORDER BY p.id")
    List<UUID> findLinkableAsRecipient(@Param("key") String key,
                                       @Param("closed") Collection<ExternalParcelStatus> closed,
                                       @Param("since") LocalDateTime since);

    /**
     * Les colis rattachés au compte (expéditeur ou destinataire), le plus récent d'abord, bornés à 100. Les colis
     * anonymisés (retention écoulée) n'y figurent plus.
     */
    @Query("SELECT p FROM ExternalParcelEntity p WHERE (p.senderUserId = :userId OR p.recipientUserId = :userId) "
            + "AND p.anonymizedAt IS NULL ORDER BY p.createdAt DESC, p.id")
    List<ExternalParcelEntity> findLinkedTo(@Param("userId") UUID userId, Pageable pageable);

    /** Un colis à interroger et son trajet : la tâche planifiée regroupe les colis par trajet. */
    interface ParcelToAsk {
        UUID getId();

        UUID getAnnouncementId();
    }

    /**
     * Colis arrivés dont la question de livraison est due et n'a pas encore été poussée pour cette échéance (tâche
     * planifiée). Le plus ancien d'abord, identifiants et trajet seuls : la tâche regroupe par trajet, puis relit
     * chaque colis sous verrou, dans la transaction du trajet.
     */
    @Query("SELECT p.id AS id, p.announcementId AS announcementId FROM ExternalParcelEntity p "
            + "WHERE p.status = com.yadony.api.externalparcels.ExternalParcelStatus.ARRIVED "
            + "AND p.anonymizedAt IS NULL AND p.deliveryQuestionDueAt <= :now "
            + "AND (p.deliveryQuestionNotifiedAt IS NULL OR p.deliveryQuestionNotifiedAt < p.deliveryQuestionDueAt) "
            + "ORDER BY p.deliveryQuestionDueAt, p.id")
    List<ParcelToAsk> findToAsk(@Param("now") LocalDateTime now, Pageable pageable);

    /**
     * Candidats à l'anonymisation, par identifiant croissant à partir de {@code afterId} (lecture par pages sans saut :
     * les colis anonymisés sortent du résultat), pas encore anonymisés : les colis clos créés avant
     * {@code createdBefore}, et tous les colis, quel que soit leur statut, créés avant {@code openCreatedBefore}
     * (colis jamais clos). {@code createdBefore} est un préfiltre sûr (un colis ne se clôt jamais avant sa création) ;
     * l'instant de clôture exact vient de {@link ExternalParcelClosing}, qu'une requête ne peut pas répéter sans le
     * dupliquer.
     */
    @Query("SELECT p.id FROM ExternalParcelEntity p WHERE p.anonymizedAt IS NULL "
            + "AND ((p.status IN :closed AND p.createdAt < :createdBefore) OR p.createdAt < :openCreatedBefore) "
            + "AND p.id > :afterId ORDER BY p.id")
    List<UUID> findRetentionCandidates(@Param("closed") Collection<ExternalParcelStatus> closed,
                                       @Param("createdBefore") LocalDateTime createdBefore,
                                       @Param("openCreatedBefore") LocalDateTime openCreatedBefore,
                                       @Param("afterId") UUID afterId, Pageable pageable);

    /** Un trajet qui a au moins une question de livraison due, et l'échéance la plus ancienne de ses colis. */
    interface QuestionDueTrip {
        UUID getAnnouncementId();

        LocalDateTime getMinDue();
    }

    /**
     * Première page des trajets qui ont au moins un colis arrivé dont la question est due (index partiel
     * {@code idx_external_parcels_delivery_question_due}), le plus anciennement échu d'abord, bornée par
     * {@code pageable} ; le port des trajets la réduit ensuite à ceux du compte. Les pages suivantes passent par
     * {@link #findTripsWithQuestionDueAfter} (clé (échéance la plus ancienne, trajet)).
     */
    @Query("SELECT p.announcementId AS announcementId, MIN(p.deliveryQuestionDueAt) AS minDue "
            + "FROM ExternalParcelEntity p "
            + "WHERE p.status = com.yadony.api.externalparcels.ExternalParcelStatus.ARRIVED "
            + "AND p.anonymizedAt IS NULL AND p.deliveryQuestionDueAt <= :now "
            + "GROUP BY p.announcementId ORDER BY MIN(p.deliveryQuestionDueAt), p.announcementId")
    List<QuestionDueTrip> findTripsWithQuestionDue(@Param("now") LocalDateTime now, Pageable pageable);

    /**
     * Page suivante de {@link #findTripsWithQuestionDue}, strictement après la clé (échéance la plus ancienne
     * {@code afterDue}, trajet {@code afterId}) : pagination par clé, sans décalage, même ordre.
     */
    @Query("SELECT p.announcementId AS announcementId, MIN(p.deliveryQuestionDueAt) AS minDue "
            + "FROM ExternalParcelEntity p "
            + "WHERE p.status = com.yadony.api.externalparcels.ExternalParcelStatus.ARRIVED "
            + "AND p.anonymizedAt IS NULL AND p.deliveryQuestionDueAt <= :now "
            + "GROUP BY p.announcementId "
            + "HAVING MIN(p.deliveryQuestionDueAt) > :afterDue "
            + "OR (MIN(p.deliveryQuestionDueAt) = :afterDue AND p.announcementId > :afterId) "
            + "ORDER BY MIN(p.deliveryQuestionDueAt), p.announcementId")
    List<QuestionDueTrip> findTripsWithQuestionDueAfter(@Param("now") LocalDateTime now,
                                                        @Param("afterDue") LocalDateTime afterDue,
                                                        @Param("afterId") UUID afterId, Pageable pageable);

    /**
     * Questions de livraison dues sur ces trajets : colis arrivés dont l'échéance est passée, la plus ancienne
     * d'abord (liste « à confirmer » du créateur et du porteur).
     */
    @Query("SELECT p FROM ExternalParcelEntity p WHERE p.status = com.yadony.api.externalparcels.ExternalParcelStatus.ARRIVED "
            + "AND p.anonymizedAt IS NULL AND p.deliveryQuestionDueAt <= :now AND p.announcementId IN :announcementIds "
            + "ORDER BY p.deliveryQuestionDueAt, p.id")
    List<ExternalParcelEntity> findQuestionsDue(@Param("announcementIds") Collection<UUID> announcementIds,
                                                @Param("now") LocalDateTime now, Pageable pageable);
}
