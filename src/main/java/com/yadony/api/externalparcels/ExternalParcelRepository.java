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

    /** Un colis du trajet dans cet état, arrivé depuis {@code since} (colis arrivés qui retiennent le trajet). */
    boolean existsByAnnouncementIdAndStatusAndArrivedAtGreaterThanEqual(UUID announcementId,
                                                                         ExternalParcelStatus status,
                                                                         LocalDateTime since);

    /** Parmi ces trajets, ceux qui portent au moins un colis hors Yadony (non supprimé). */
    @Query("SELECT DISTINCT p.announcementId FROM ExternalParcelEntity p WHERE p.announcementId IN :ids")
    List<UUID> findAnnouncementIdsAmong(@Param("ids") Collection<UUID> announcementIds);

    Optional<ExternalParcelEntity> findByPublicTokenHash(String publicTokenHash);

    /**
     * Clés photo des colis sous ce préfixe, colis supprimés logiquement compris (requête native : le
     * {@code @Where} ne s'applique pas) : le rapprochement R2 garde toute photo encore portée par un colis. Une clé
     * nulle (colis anonymisé, photo déjà supprimée par la rétention) n'est pas lue.
     */
    @Query(value = "SELECT photo_key FROM external_parcels WHERE photo_key IS NOT NULL "
            + "AND (photo_key LIKE CONCAT(:prefix, '%') OR photo_key LIKE CONCAT('%/', :prefix, '%'))",
            nativeQuery = true)
    List<String> findPhotoKeysMatchingIncludingDeleted(@Param("prefix") String prefix);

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

    /**
     * Questions de livraison dues sur les trajets créés par ce compte (copie {@code trip_creator_id}, index partiel
     * {@code idx_external_parcels_creator_question_due}) : la plus ancienne d'abord, bornée par {@code pageable}. Le
     * travail dépend des colis du compte seulement, jamais des questions sans réponse des autres.
     */
    @Query("SELECT p FROM ExternalParcelEntity p WHERE p.status = com.yadony.api.externalparcels.ExternalParcelStatus.ARRIVED "
            + "AND p.anonymizedAt IS NULL AND p.deliveryQuestionDueAt <= :now AND p.tripCreatorId = :userId "
            + "ORDER BY p.deliveryQuestionDueAt, p.id")
    List<ExternalParcelEntity> findQuestionsDueForTripCreator(@Param("userId") UUID userId,
                                                              @Param("now") LocalDateTime now, Pageable pageable);

    /**
     * Questions de livraison dues sur ces trajets : colis arrivés dont l'échéance est passée, la plus ancienne
     * d'abord (liste « à confirmer » du porteur, sur les trajets qu'il porte).
     */
    @Query("SELECT p FROM ExternalParcelEntity p WHERE p.status = com.yadony.api.externalparcels.ExternalParcelStatus.ARRIVED "
            + "AND p.anonymizedAt IS NULL AND p.deliveryQuestionDueAt <= :now AND p.announcementId IN :announcementIds "
            + "ORDER BY p.deliveryQuestionDueAt, p.id")
    List<ExternalParcelEntity> findQuestionsDue(@Param("announcementIds") Collection<UUID> announcementIds,
                                                @Param("now") LocalDateTime now, Pageable pageable);

    /**
     * Un colis et ce que son trajet dit du guichet d'un magasin : trajet, société qui l'a créé, magasins aux deux bouts.
     * Lu par {@link ExternalParcelsAtStoreAdapter}.
     */
    interface StoreRow {
        UUID getId();

        UUID getAnnouncementId();

        java.time.LocalDate getDepartureDate();

        String getDepartureCity();

        String getArrivalCity();

        UUID getCompanyId();

        UUID getDepartureStoreId();

        UUID getArrivalStoreId();
    }

    /** Colonnes de {@link StoreRow} : le colis joint à son trajet (jointure sur entités, sans lien JPA entre paquets). */
    String STORE_ROW = "SELECT p.id AS id, p.announcementId AS announcementId, a.departureDate AS departureDate, "
            + "a.departureCity AS departureCity, a.arrivalCity AS arrivalCity, a.travelerId AS companyId, "
            + "a.departureStoreId AS departureStoreId, a.arrivalStoreId AS arrivalStoreId "
            + "FROM ExternalParcelEntity p JOIN AnnouncementEntity a ON a.id = p.announcementId ";

    /**
     * Le magasin appartient à la société qui a créé le trajet : un trajet d'une autre société qui désignerait ce
     * magasin (à tort) n'ouvre rien, comme dans la liste des colis Yadony.
     */
    String STORE_OF_TRIP_COMPANY = "AND EXISTS (SELECT 1 FROM StoreEntity s WHERE s.id = :storeId "
            + "AND s.companyId = a.travelerId) ";

    /**
     * Numéro exact, si la saisie en est un : filtré en SQL avant la coupe des 500 lignes, pour qu'un colis précis ne
     * soit jamais écarté par la borne. {@code :number} vide : pas de filtre (pas de {@code IS NULL}, que PostgreSQL ne
     * type pas sur un paramètre nul).
     */
    String EXACT_NUMBER = "AND (:number = '' OR p.trackingNumber = :number) ";

    /** Colis dans cet état sur les trajets dont {@code storeId} est le magasin d'arrivée, par date de départ puis numéro. */
    @Query(STORE_ROW + "WHERE a.arrivalStoreId = :storeId AND p.status = :status " + STORE_OF_TRIP_COMPANY
            + EXACT_NUMBER + "ORDER BY a.departureDate, p.trackingNumber, p.id")
    List<StoreRow> findAtArrivalStore(@Param("storeId") UUID storeId, @Param("status") ExternalParcelStatus status,
                                      @Param("number") String number, Pageable pageable);

    /** Colis dans cet état sur les trajets dont {@code storeId} est le magasin de départ, par date de départ puis numéro. */
    @Query(STORE_ROW + "WHERE a.departureStoreId = :storeId AND p.status = :status " + STORE_OF_TRIP_COMPANY
            + EXACT_NUMBER + "ORDER BY a.departureDate, p.trackingNumber, p.id")
    List<StoreRow> findAtDepartureStore(@Param("storeId") UUID storeId, @Param("status") ExternalParcelStatus status,
                                        @Param("number") String number, Pageable pageable);

    /** Le colis et son trajet, sans condition de magasin (recherche du guichet : c'est l'appelant qui tranche). */
    @Query(STORE_ROW + "WHERE p.id = :id")
    Optional<StoreRow> findStoreRowById(@Param("id") UUID id);

    /** Nombre de colis encore au magasin de départ d'un trajet. */
    interface TripCount {
        UUID getAnnouncementId();

        long getParcelCount();
    }

    @Query("SELECT p.announcementId AS announcementId, COUNT(p) AS parcelCount FROM ExternalParcelEntity p "
            + "WHERE p.announcementId IN :ids AND p.status = :status GROUP BY p.announcementId")
    List<TripCount> countByAnnouncementIdInAndStatus(@Param("ids") Collection<UUID> announcementIds,
                                                      @Param("status") ExternalParcelStatus status);
}
