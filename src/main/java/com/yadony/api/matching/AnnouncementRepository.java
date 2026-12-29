package com.yadony.api.matching;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface AnnouncementRepository extends JpaRepository<AnnouncementEntity, UUID>, AnnouncementRankingQueries,
        JpaSpecificationExecutor<AnnouncementEntity> {

    Page<AnnouncementEntity> findByTravelerId(UUID travelerId, Pageable pageable);

    /** Export CSV admin : annonces créées sur la période, ordre chronologique (supprimées exclues par @Where). */
    List<AnnouncementEntity> findAllByCreatedAtBetweenOrderByCreatedAtAsc(LocalDateTime from, LocalDateTime to);

    Page<AnnouncementEntity> findByTravelerIdAndStatus(UUID travelerId, AnnouncementStatus status, Pageable pageable);

    boolean existsBySourceRecurrenceIdAndDepartureDate(UUID sourceRecurrenceId, LocalDate departureDate);

    /** Une série a-t-elle déjà un trajet vivant à cette date (trajet récurrent par dates). */
    boolean existsBySeriesIdAndDepartureDateAndStatusNotIn(
            UUID seriesId, LocalDate departureDate, java.util.Collection<AnnouncementStatus> statuses);

    @Query("""
            SELECT a FROM AnnouncementEntity a
            WHERE a.travelerId = :travelerId
              AND (:status    IS NULL OR a.status = :status)
              AND (:q         IS NULL
                   OR UPPER(a.departureCity) LIKE UPPER(CONCAT('%', CAST(:q AS string), '%'))
                   OR UPPER(a.arrivalCity)   LIKE UPPER(CONCAT('%', CAST(:q AS string), '%')))
              AND (CAST(:date AS date) IS NULL OR a.departureDate = :date)
              AND (CAST(:dateFrom AS date) IS NULL OR a.departureDate >= :dateFrom)
              AND (CAST(:dateTo AS date) IS NULL OR a.departureDate <= :dateTo)
              AND (:departure IS NULL OR LOWER(a.departureCity) = LOWER(CAST(:departure AS string)))
              AND (:arrival   IS NULL OR LOWER(a.arrivalCity)   = LOWER(CAST(:arrival AS string)))
            ORDER BY a.createdAt DESC
            """)
    Page<AnnouncementEntity> findByTravelerIdFiltered(
            @Param("travelerId") UUID travelerId,
            @Param("status")     AnnouncementStatus status,
            @Param("q")          String q,
            @Param("date")       java.time.LocalDate date,
            @Param("dateFrom")   java.time.LocalDate dateFrom,
            @Param("dateTo")     java.time.LocalDate dateTo,
            @Param("departure")  String departure,
            @Param("arrival")    String arrival,
            Pageable pageable);

    /**
     * Broad, timezone-agnostic candidate set: ACTIVE/FULL announcements departing
     * on or before {@code maxDate}. The precise "has departed" decision is made
     * per-announcement in the service, using each trip's OWN timezone (a Dakar
     * departure must be evaluated in Dakar time, not a global Europe/Paris now).
     * {@code maxDate} should include a 1-day buffer to cover any zone offset.
     */
    @Query("""
        SELECT a FROM AnnouncementEntity a
        WHERE a.status IN ('ACTIVE', 'FULL')
        AND a.departureDate <= :maxDate
    """)
    List<AnnouncementEntity> findActiveOrFullDepartingOnOrBefore(
        @Param("maxDate") LocalDate maxDate
    );

    /**
     * Même recherche que {@link #findActiveOrFullDepartingOnOrBefore}, bornée aux trajets
     * d'un voyageur : l'ouverture de « Mes trajets » ne bascule que les siens (le scheduler
     * horaire couvre tous les autres).
     */
    @Query("""
        SELECT a FROM AnnouncementEntity a
        WHERE a.travelerId = :travelerId
        AND a.status IN ('ACTIVE', 'FULL')
        AND a.departureDate <= :maxDate
    """)
    List<AnnouncementEntity> findActiveOrFullDepartingOnOrBeforeForTraveler(
        @Param("maxDate") LocalDate maxDate,
        @Param("travelerId") UUID travelerId
    );

    /**
     * Returns IDs of announcements whose pickup coordinates fall within {@code radiusKm}
     * of (lat, lng). Excludes rows with NULL pickup coordinates.
     * Uses Haversine formula (Earth radius = 6371 km).
     *
     * <p>Returns UUIDs as {@code String} to remain compatible with both PostgreSQL
     * (which returns UUID objects) and H2 in test mode (which may return byte arrays).
     * Callers must convert via {@code UUID.fromString(...)}.
     */
    @Query(value = """
        SELECT CAST(id AS VARCHAR) FROM announcements
        WHERE deleted_at IS NULL
          AND status = 'ACTIVE'
          AND hidden = FALSE
          AND pickup_lat IS NOT NULL
          AND pickup_lng IS NOT NULL
          AND (
            6371 * acos(
              cos(radians(:lat)) * cos(radians(pickup_lat))
              * cos(radians(pickup_lng) - radians(:lng))
              + sin(radians(:lat)) * sin(radians(pickup_lat))
            )
          ) <= :radiusKm
        """, nativeQuery = true)
    List<String> findIdsWithinPickupRadius(
        @Param("lat") double lat,
        @Param("lng") double lng,
        @Param("radiusKm") double radiusKm
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT a FROM AnnouncementEntity a WHERE a.id = :id AND a.deletedAt IS NULL")
    Optional<AnnouncementEntity> findByIdForUpdate(@Param("id") UUID id);

    /**
     * Trajets « En cours » sans aucun colis Yadony en route, par identifiant croissant à partir de {@code afterId}
     * (lecture par pages sans saut), bornés par {@code pageable} : candidats du rattrapage de fin des trajets
     * ({@code TripCompletionSweepJob}), filtrés ensuite sur ceux qui portent des colis hors Yadony.
     */
    @Query("SELECT a.id FROM AnnouncementEntity a "
            + "WHERE a.status = com.yadony.api.matching.AnnouncementStatus.IN_PROGRESS AND a.id > :afterId "
            + "AND NOT EXISTS (SELECT b.id FROM BidEntity b WHERE b.announcementId = a.id AND b.status IN :inFlight) "
            + "ORDER BY a.id")
    List<UUID> findInProgressIdsWithoutBidsIn(@Param("inFlight") java.util.Collection<BidStatus> inFlight,
                                              @Param("afterId") UUID afterId, Pageable pageable);

    /**
     * Verrou de ligne du trajet, tenu jusqu'à la fin de la transaction, par un UPDATE neutre
     * (exécutable aussi sous H2, contrairement au {@code SELECT … FOR NO KEY UPDATE} de
     * {@link #findByIdForUpdate}, avec lequel il entre en conflit sous PostgreSQL). À appeler
     * AVANT de charger le trajet : la lecture qui suit voit le dernier état commité. Sérialise
     * le changement de devise (FLUTTER-KV) avec la création d'un bid, d'une proposition de
     * négociation ou la liaison du trajet à une demande d'envoi.
     *
     * @return 1 si le trajet existe, 0 sinon
     */
    @org.springframework.data.jpa.repository.Modifying
    @Query("UPDATE AnnouncementEntity a SET a.currency = a.currency WHERE a.id = :id")
    int lockForUpdate(@Param("id") UUID id);

    /**
     * Volume restant d'un trajet lu en base (requête scalaire, jamais l'entité en cache de la session) : à lire après
     * {@link #lockForUpdate}, pour voir le dernier état commité même si le trajet a déjà été chargé dans la transaction.
     */
    @Query("SELECT a.availableVolumeM3 FROM AnnouncementEntity a WHERE a.id = :id")
    Optional<java.math.BigDecimal> findAvailableVolumeM3ById(@Param("id") UUID id);

    /** Kilos restants d'un trajet lus en base : pendant au kilo de {@link #findAvailableVolumeM3ById}. */
    @Query("SELECT a.availableKg FROM AnnouncementEntity a WHERE a.id = :id")
    Optional<java.math.BigDecimal> findAvailableKgById(@Param("id") UUID id);

    long countByTravelerIdAndCreatedAtBetween(UUID travelerId, LocalDateTime from, LocalDateTime to);

    long countByTravelerIdAndCreatedAtBetweenAndStatusNot(
            UUID travelerId, LocalDateTime from, LocalDateTime to, AnnouncementStatus status);

    /**
     * Trajets du voyageur publiés dans la période [from, to[, pour la limite mensuelle : ceux dont la date de
     * publication ({@code published_at}, V371) y tombe, quel que soit leur statut actuel. SQL natif, volontairement
     * SANS le filtre {@code deleted_at} de l'entité : supprimer un trajet publié ne doit pas libérer le quota.
     * Une modification, une offre acceptée ou un passage FULL ne changent rien ; un brouillon jamais publié
     * (date nulle) n'est pas compté. Intervalle semi-ouvert : aucune seconde ne reste hors de tout mois.
     */
    @Query(value = "SELECT count(*) FROM announcements WHERE traveler_id = :travelerId "
            + "AND published_at >= :from AND published_at < :to", nativeQuery = true)
    long countPublishedInPeriod(@Param("travelerId") UUID travelerId,
                                @Param("from") LocalDateTime from, @Param("to") LocalDateTime to);

    /**
     * Plafond hebdomadaire : trajets que la personne a créés ({@code traveler_id}) OU qu'elle porte pour une
     * société ({@code carrier_id}), dont le jour de départ tombe dans [from, to] (bornes incluses : du lundi au
     * dimanche). Même prédicat que {@link #countPublishedInPeriod} : publié au moins une fois
     * ({@code published_at} posée), quel que soit le statut actuel, sans le filtre {@code deleted_at} ; un brouillon
     * jamais publié ne compte pas. Un porteur retiré ou remplacé ({@code carrier_id} remis à nul ou changé) libère
     * sa place sans autre écriture.
     */
    @Query(value = "SELECT count(*) FROM announcements WHERE (traveler_id = :userId OR carrier_id = :userId) "
            + "AND published_at IS NOT NULL AND departure_date >= :from AND departure_date <= :to", nativeQuery = true)
    long countCreatedOrCarriedByDepartureDate(@Param("userId") UUID userId,
                                              @Param("from") java.time.LocalDate from,
                                              @Param("to") java.time.LocalDate to);

    long countByTravelerIdAndStatusAndCreatedAtBetween(
            UUID travelerId, AnnouncementStatus status, LocalDateTime from, LocalDateTime to);

    long countByTravelerIdAndStatus(UUID travelerId, AnnouncementStatus status);

    /** Date de création de la dernière annonce publiée (hors brouillon) du voyageur, ou null. */
    @Query("SELECT max(a.createdAt) FROM AnnouncementEntity a WHERE a.travelerId = :travelerId "
            + "AND a.status <> com.yadony.api.matching.AnnouncementStatus.DRAFT")
    LocalDateTime findLastNonDraftCreatedAt(@Param("travelerId") UUID travelerId);

    /** Étapes d'un voyage (FLUTTER-4D), dans l'ordre du voyage ; hors soft-delete. */
    List<AnnouncementEntity> findByTripGroupIdOrderByTripLegIndexAsc(UUID tripGroupId);

    /**
     * Trajet déjà créé par ce voyageur sous cette clé {@code Idempotency-Key} (V400), hors soft-delete :
     * servi par l'index unique partiel {@code uq_announcements_traveler_idempotency_key}.
     */
    Optional<AnnouncementEntity> findByTravelerIdAndIdempotencyKey(UUID travelerId, String idempotencyKey);

    /** Étapes encore présentes d'un voyage (FLUTTER-4D). */
    long countByTripGroupId(UUID tripGroupId);

    /** Variante par lot de {@link #countByTripGroupId} : une ligne {@code [tripGroupId, count]} par voyage. */
    @Query("SELECT a.tripGroupId, COUNT(a) FROM AnnouncementEntity a WHERE a.tripGroupId IN :ids GROUP BY a.tripGroupId")
    List<Object[]> countByTripGroupIds(@Param("ids") java.util.Collection<UUID> ids);

    /** Étapes de plusieurs voyages en une requête (pages de « Mes trajets », back-office). */
    List<AnnouncementEntity> findByTripGroupIdIn(java.util.Collection<UUID> tripGroupIds);

    /** Trajets actifs (statuts donnés) ou terminés depuis {@code completedSince}, les plus récents d'abord. */
    @Query("""
        SELECT a FROM AnnouncementEntity a
        WHERE a.travelerId = :travelerId
          AND (a.status IN :statuses
               OR (a.status = com.yadony.api.matching.AnnouncementStatus.COMPLETED
                   AND a.updatedAt >= :completedSince))
        ORDER BY a.updatedAt DESC, a.id DESC
        """)
    List<AnnouncementEntity> findAdminRecentByTraveler(
            @Param("travelerId") UUID travelerId,
            @Param("statuses") java.util.Collection<AnnouncementStatus> statuses,
            @Param("completedSince") java.time.LocalDateTime completedSince,
            Pageable pageable);

    long countByTravelerIdAndStatusIn(
            UUID travelerId, java.util.Collection<AnnouncementStatus> statuses);

    @Query("""
        SELECT new com.yadony.api.matching.dto.TravelerStatsDto$DestinationStat(
            a.departureCity, a.arrivalCity, COUNT(a))
        FROM AnnouncementEntity a
        WHERE a.travelerId = :travelerId
          AND a.status <> com.yadony.api.matching.AnnouncementStatus.DRAFT
        GROUP BY a.departureCity, a.arrivalCity
        ORDER BY COUNT(a) DESC
    """)
    List<com.yadony.api.matching.dto.TravelerStatsDto.DestinationStat> findTopDestinationsForTraveler(
            @Param("travelerId") UUID travelerId, org.springframework.data.domain.Pageable pageable);

    /**
     * Rappel de départ du suivi voyageur : trajets publiés dont le départ tombe dans la plage de
     * dates (marge d'un jour pour les fuseaux) et dont le rappel n'est pas encore parti. L'heure
     * exacte est jugée en Java, avec le fuseau de chaque trajet.
     */
    @Query("""
        SELECT a FROM AnnouncementEntity a
        WHERE a.status IN (com.yadony.api.matching.AnnouncementStatus.ACTIVE, com.yadony.api.matching.AnnouncementStatus.FULL, com.yadony.api.matching.AnnouncementStatus.IN_PROGRESS)
        AND a.departurePromptSentAt IS NULL
        AND a.departureDate BETWEEN :from AND :to
    """)
    List<AnnouncementEntity> findDeparturePromptCandidates(@Param("from") LocalDate from,
                                                           @Param("to") LocalDate to);

    /** Rappel d'arrivée : jour d'arrivée effectif dans la plage, heure d'arrivée connue. */
    @Query("""
        SELECT a FROM AnnouncementEntity a
        WHERE a.status IN (com.yadony.api.matching.AnnouncementStatus.ACTIVE, com.yadony.api.matching.AnnouncementStatus.FULL, com.yadony.api.matching.AnnouncementStatus.IN_PROGRESS, com.yadony.api.matching.AnnouncementStatus.COMPLETED)
        AND a.arrivalPromptSentAt IS NULL
        AND a.arrivalTime IS NOT NULL
        AND COALESCE(a.arrivalDate, a.departureDate) BETWEEN :from AND :to
    """)
    List<AnnouncementEntity> findArrivalPromptCandidates(@Param("from") LocalDate from,
                                                         @Param("to") LocalDate to);

    /** Réserve le rappel de départ : 1 si ce passage l'a pris, 0 si un autre l'a déjà envoyé. */
    @Modifying
    @Transactional
    @Query("UPDATE AnnouncementEntity a SET a.departurePromptSentAt = :now "
           + "WHERE a.id = :id AND a.departurePromptSentAt IS NULL")
    int claimDeparturePrompt(@Param("id") UUID id, @Param("now") java.time.OffsetDateTime now);

    /** Réserve le rappel d'arrivée, même principe. */
    @Modifying
    @Transactional
    @Query("UPDATE AnnouncementEntity a SET a.arrivalPromptSentAt = :now "
           + "WHERE a.id = :id AND a.arrivalPromptSentAt IS NULL")
    int claimArrivalPrompt(@Param("id") UUID id, @Param("now") java.time.OffsetDateTime now);

    @Modifying
    @Query("UPDATE AnnouncementEntity a SET a.travelerIsPro = :isPro " +
           "WHERE a.travelerId = :travelerId AND a.status IN " +
           "(com.yadony.api.matching.AnnouncementStatus.ACTIVE, com.yadony.api.matching.AnnouncementStatus.FULL)")
    int updateTravelerProStatus(@Param("travelerId") UUID travelerId, @Param("isPro") boolean isPro);

    @Modifying
    @Query("UPDATE AnnouncementEntity a SET a.travelerIsGpPro = :gpPro " +
           "WHERE a.travelerId = :travelerId AND a.status IN " +
           "(com.yadony.api.matching.AnnouncementStatus.ACTIVE, com.yadony.api.matching.AnnouncementStatus.FULL)")
    int updateTravelerGpProStatus(@Param("travelerId") UUID travelerId, @Param("gpPro") boolean gpPro);

    @Query("SELECT a FROM AnnouncementEntity a WHERE a.travelerId = :travelerId " +
           "AND a.status IN (com.yadony.api.matching.AnnouncementStatus.ACTIVE, com.yadony.api.matching.AnnouncementStatus.FULL)")
    List<AnnouncementEntity> findActiveByTravelerId(@Param("travelerId") UUID travelerId);

    /**
     * Incremente le compteur de vues de la page publique de partage (affiche).
     *
     * Volontairement une requete de mise a jour directe et non un load + save :
     * la page est publique et anonyme, un compteur ne doit ni declencher le
     * versioning optimiste de l'entite ni repousser {@code updated_at}, qui
     * porte une semantique metier (derniere modification par le voyageur).
     * COALESCE couvre les lignes anterieures a la migration V213, ou la colonne
     * vaut NULL.
     */
    @Modifying
    @Transactional
    @Query("UPDATE AnnouncementEntity a SET a.shareViewCount = COALESCE(a.shareViewCount, 0) + 1 "
           + "WHERE a.id = :id")
    int incrementShareViewCount(@Param("id") UUID id);

    /**
     * Porteur d'un trajet de société ({@code null} : retiré). Seule écriture de {@code carrier_id}, colonne en
     * lecture seule dans l'entité : ni {@code updated_at} ni les autres colonnes ne bougent. Les écritures en
     * attente partent avant (trajet tout juste créé) ; le contexte n'est pas vidé.
     */
    @Modifying(flushAutomatically = true)
    @Query("UPDATE AnnouncementEntity a SET a.carrierId = :carrierId WHERE a.id = :id")
    int assignCarrier(@Param("id") UUID id, @Param("carrierId") UUID carrierId);

    /**
     * Trajets portés par ce compte (porteur désigné) partis depuis {@code since} ou à venir, les plus récents d'abord,
     * bornés par {@code pageable} ; supprimés exclus (colis hors Yadony : questions de livraison du porteur).
     */
    @Query("SELECT a.id FROM AnnouncementEntity a WHERE a.carrierId = :userId AND a.departureDate >= :since "
            + "ORDER BY a.departureDate DESC, a.id")
    List<UUID> findIdsCarriedSince(@Param("userId") UUID userId, @Param("since") LocalDate since,
                                   Pageable pageable);

    /** Colis du trajet déjà remis au voyageur : au moins un scan DEPART. Au-delà de 0, le porteur est figé. */
    @Query("SELECT COUNT(b) FROM BidEntity b WHERE b.announcementId = :announcementId "
           + "AND EXISTS (SELECT 1 FROM TrackingEventEntity t WHERE t.bidId = b.id "
           + "AND t.eventType = com.yadony.api.tracking.TrackingEventType.DEPART)")
    long countRemittedBids(@Param("announcementId") UUID announcementId);

    /**
     * Sur un trajet avec magasin de départ, le porteur tient-il déjà un colis ? Un colis du trajet remis au voyageur
     * depuis le magasin (au moins un scan TRANSIT, passage 2 ; point tranché 2 : un DEPART n'y est que la réception
     * au magasin, ce n'est donc pas {@link #countRemittedBids}), ou dont le DEPART a été scanné par {@code carrierId}
     * lui-même ({@code tracking_events.actor_id}, relecture tour 1, décision A). Une seule requête ; {@code carrierId}
     * nul ne compte que les TRANSIT.
     */
    @Query("SELECT CASE WHEN COUNT(t) > 0 THEN true ELSE false END FROM TrackingEventEntity t, BidEntity b "
           + "WHERE t.bidId = b.id AND b.announcementId = :announcementId "
           + "AND (t.eventType = com.yadony.api.tracking.TrackingEventType.TRANSIT "
           + "OR (t.eventType = com.yadony.api.tracking.TrackingEventType.DEPART AND t.actorId = :carrierId))")
    boolean existsHandedToCarrierOrDepartedBy(@Param("announcementId") UUID announcementId,
                                              @Param("carrierId") UUID carrierId);

    /**
     * Colis du trajet arrivés ou livrés : statut ARRIVED ou COMPLETED, ou scan ARRIVEE (livraison confirmée) ou
     * STORE_ARRIVAL (reçu au magasin d'arrivée, même si le colis a changé de statut depuis). Au-delà de 0, le magasin
     * d'arrivée du trajet est figé.
     */
    @Query("SELECT COUNT(b) FROM BidEntity b WHERE b.announcementId = :announcementId "
           + "AND (b.status IN (com.yadony.api.matching.BidStatus.ARRIVED, com.yadony.api.matching.BidStatus.COMPLETED) "
           + "OR EXISTS (SELECT 1 FROM TrackingEventEntity t WHERE t.bidId = b.id "
           + "AND t.eventType IN (com.yadony.api.tracking.TrackingEventType.ARRIVEE, "
           + "com.yadony.api.tracking.TrackingEventType.STORE_ARRIVAL)))")
    long countArrivedOrDeliveredBids(@Param("announcementId") UUID announcementId);

    /**
     * Trajets à venir sans porteur dont le jour de départ tombe dans la fenêtre, pas encore au dernier stade de
     * rappel ({@code carrier_reminder_stage < 2}). Fenêtre grossière en dates : l'instant exact (fuseau du trajet)
     * est tranché par {@code CarrierStates}. Créateur société seulement (même définition que {@code CompanyPolicy#isCompany}).
     */
    @Query("SELECT a FROM AnnouncementEntity a WHERE a.carrierId IS NULL AND a.departedAt IS NULL "
           + "AND a.carrierReminderStage < 2 AND a.departureDate BETWEEN :from AND :to "
           + "AND a.travelerId IN (SELECT u.id FROM UserEntity u WHERE u.gpPro = true "
           + "AND u.businessName IS NOT NULL AND TRIM(u.businessName) <> '' "
           + "AND u.businessCountry IS NOT NULL AND TRIM(u.businessCountry) <> '') "
           + "AND a.status IN (com.yadony.api.matching.AnnouncementStatus.ACTIVE, "
           + "com.yadony.api.matching.AnnouncementStatus.FULL) ORDER BY a.departureDate ASC")
    List<AnnouncementEntity> findCompanyTripsWithoutCarrierDepartingBetween(@Param("from") java.time.LocalDate from,
                                                                            @Param("to") java.time.LocalDate to);

    /**
     * Fait avancer le stade de rappel de façon atomique : 1 seul appelant gagne (retour 1), donc une seule
     * notification, même si deux exécutions se chevauchent. Rien ne change si un porteur vient d'être associé.
     */
    @Modifying
    @Query("UPDATE AnnouncementEntity a SET a.carrierReminderStage = :stage WHERE a.id = :id "
           + "AND a.carrierId IS NULL AND a.carrierReminderStage < :stage")
    int advanceCarrierReminderStage(@Param("id") UUID id, @Param("stage") short stage);

    /**
     * Porteurs distincts des trajets à venir d'une société (ni partis ni annulés, ni brouillons) : ceux qui doivent
     * apprendre que la société a perdu son statut. Un trajet que la société porte elle-même n'en fait pas partie.
     */
    @Query("SELECT DISTINCT a.carrierId FROM AnnouncementEntity a WHERE a.travelerId = :companyId "
           + "AND a.carrierId IS NOT NULL AND a.carrierId <> a.travelerId AND a.departedAt IS NULL "
           + "AND a.status IN (com.yadony.api.matching.AnnouncementStatus.ACTIVE, "
           + "com.yadony.api.matching.AnnouncementStatus.FULL)")
    List<UUID> findDistinctCarrierIdsOfUpcomingTripsByCompany(@Param("companyId") UUID companyId);

    /** Trajets d'une société portés par ce membre, tous statuts. */
    List<AnnouncementEntity> findByTravelerIdAndCarrierId(UUID travelerId, UUID carrierId);

    /** Trajets confiés à ce porteur, par date de départ. */
    List<AnnouncementEntity> findByCarrierIdAndStatusInOrderByDepartureDateAsc(
            UUID carrierId, java.util.Collection<AnnouncementStatus> statuses);

    /**
     * Returns the next upcoming announcement for a given traveler on a specific corridor
     * (departureCity → arrivalCity) with a departure date >= fromDate.
     * Only ACTIVE or FULL announcements are considered (not COMPLETED, CANCELLED, ARCHIVED).
     * Used by RebookingService for 1-tap rebooking.
     */
    @Query("""
        SELECT a FROM AnnouncementEntity a
        WHERE a.travelerId = :travelerId
          AND a.departureCity = :departureCity
          AND a.arrivalCity   = :arrivalCity
          AND a.departureDate >= :fromDate
          AND a.status IN (
              com.yadony.api.matching.AnnouncementStatus.ACTIVE,
              com.yadony.api.matching.AnnouncementStatus.FULL)
        ORDER BY a.departureDate ASC
        """)
    Optional<AnnouncementEntity> findNextUpcomingByTravelerAndCities(
        @Param("travelerId")    UUID travelerId,
        @Param("departureCity") String departureCity,
        @Param("arrivalCity")   String arrivalCity,
        @Param("fromDate")      LocalDate fromDate
    );

    /**
     * Returns recent announcements on a corridor (departure→arrival) with a future or
     * today departure date, ordered newest first. Used by PriceEstimationService.
     *
     * <p>Toutes devises confondues : le marché est unifié, l'estimation moyenne sur le
     * pivot EUR puis convertit vers la devise de la demande. Cloisonner par devise
     * rendait l'estimation muette sur un corridor pourtant actif dans une autre devise.
     */
    @Query("""
        SELECT a FROM AnnouncementEntity a
        WHERE LOWER(a.departureCity) = LOWER(:departure)
          AND LOWER(a.arrivalCity)   = LOWER(:arrival)
          AND a.departureDate >= CURRENT_DATE
          AND a.status <> com.yadony.api.matching.AnnouncementStatus.DRAFT
        ORDER BY a.createdAt DESC
    """)
    List<AnnouncementEntity> findRecentByCorridor(
        @Param("departure") String departure,
        @Param("arrival") String arrival,
        org.springframework.data.domain.Pageable pageable);

    /**
     * Recalcule le pivot EUR de toutes les annonces d'une devise après un changement
     * de taux administré ({@code AdminExchangeRateController}). Bulk JPQL : ignore
     * {@code @Where}, donc réécrit aussi les lignes soft-deleted — sans conséquence,
     * le pivot y est inerte. {@code updatable = false} nulle part : le pivot est une
     * dérivée, pas une donnée métier figée.
     */
    // flushAutomatically OBLIGATOIRE avec clearAutomatically : ce bulk s'execute en
    // plein milieu de ExchangeRateUpdateService.apply(), DANS la meme transaction —
    // sans flush prealable, le clear aneantissait la modification EN ATTENTE du taux
    // (jamais flushee), commit vert, audit ecrit, table intacte (prod, 2026-09-02).
    @org.springframework.data.jpa.repository.Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
        UPDATE AnnouncementEntity a
        SET a.pricePerKgEur = ROUND(a.pricePerKg / :unitsPerEur, 4)
        WHERE UPPER(a.currency) = UPPER(:currency)
          AND a.pricePerKg IS NOT NULL
    """)
    int recomputeEurPivotForCurrency(
        @Param("currency") String currency,
        @Param("unitsPerEur") java.math.BigDecimal unitsPerEur);

    /**
     * Returns ACTIVE or FULL announcements on a corridor (departure→arrival), case-insensitive
     * city match. Mirrors PackageRequestRepository.findOpenByCorridor for the SENDER_WANTS_TRIPS
     * alert direction. No date filter (the caller applies the alert period window).
     */
    @Query("""
        SELECT a FROM AnnouncementEntity a
        WHERE LOWER(a.departureCity) = LOWER(:departureCity)
          AND LOWER(a.arrivalCity)   = LOWER(:arrivalCity)
          AND a.status IN (
              com.yadony.api.matching.AnnouncementStatus.ACTIVE,
              com.yadony.api.matching.AnnouncementStatus.FULL)
    """)
    List<AnnouncementEntity> findActiveByCorridor(
            @Param("departureCity") String departureCity,
            @Param("arrivalCity") String arrivalCity);

    /**
     * Trajets ouverts entre deux pays, du départ le plus proche au plus lointain : candidats au « trajet
     * proche » ({@link CorridorProximity}). ACTIVE seulement : une offre sur un trajet complet est refusée.
     */
    @Query("""
        SELECT a FROM AnnouncementEntity a
        WHERE UPPER(a.departureCountryCode) = :departureCountry
          AND UPPER(a.arrivalCountryCode)   = :arrivalCountry
          AND a.status = com.yadony.api.matching.AnnouncementStatus.ACTIVE
          AND a.departureDate >= :today
        ORDER BY a.departureDate ASC, a.createdAt ASC
    """)
    List<AnnouncementEntity> findActiveByCountries(
        @Param("departureCountry") String departureCountry,
        @Param("arrivalCountry") String arrivalCountry,
        @Param("today") LocalDate today);

    /**
     * Variante « zone de remise » de {@link #findActiveByCorridor} : ACTIVE/FULL
     * sur le corridor (ville→ville, insensible à la casse) ET dont le point de
     * remise (pickup) est à ≤ {@code radiusKm} du centre (haversine, rayon Terre
     * 6371 km). Requête native (acos/radians) — calque
     * {@link #findIdsWithinPickupRadius}.
     */
    @Query(value = """
        SELECT a.* FROM announcements a
        WHERE a.deleted_at IS NULL
          AND LOWER(a.departure_city) = LOWER(:departureCity)
          AND LOWER(a.arrival_city)   = LOWER(:arrivalCity)
          AND a.status IN ('ACTIVE', 'FULL')
          AND a.hidden = FALSE
          AND a.pickup_lat IS NOT NULL
          AND a.pickup_lng IS NOT NULL
          AND (
            6371 * acos(
              cos(radians(:lat)) * cos(radians(a.pickup_lat))
              * cos(radians(a.pickup_lng) - radians(:lng))
              + sin(radians(:lat)) * sin(radians(a.pickup_lat))
            )
          ) <= :radiusKm
        """, nativeQuery = true)
    List<AnnouncementEntity> findActiveByCorridorWithinPickupRadius(
            @Param("departureCity") String departureCity,
            @Param("arrivalCity") String arrivalCity,
            @Param("lat") double lat,
            @Param("lng") double lng,
            @Param("radiusKm") int radiusKm);

    /**
     * Code pays ISO-2 de la ville la plus peuplée portant ce nom (référentiel GeoNames
     * de la table {@code cities}, même règle que {@code CityRepository#findTopByNamesIgnoreCase}).
     * Filet de sécurité des trajets créés sans code pays (FLUTTER-EH) : lu ici, sur le
     * repository déjà injecté partout où un trajet naît, plutôt qu'en injectant le
     * package {@code city} (règle projet : pas d'injection entre packages).
     */
    @Query(value = """
            SELECT country_code FROM cities
            WHERE LOWER(name) = LOWER(TRIM(:name))
            ORDER BY population DESC
            LIMIT 1
            """, nativeQuery = true)
    Optional<String> findCountryCodeByCityName(@Param("name") String name);

    /**
     * Fuseau IANA de la ville de départ d'un trajet : ville la plus peuplée de ce nom,
     * celle du pays du trajet en priorité (« Paris » d'un trajet US n'est pas Europe/Paris).
     * {@code countryCode} vide quand le pays est inconnu : seule la population départage.
     * Lu sur ce repository pour la même raison que {@link #findCountryCodeByCityName}.
     */
    @Query(value = """
            SELECT timezone FROM cities
            WHERE LOWER(name) = LOWER(TRIM(:name))
            ORDER BY CASE WHEN country_code = :countryCode THEN 0 ELSE 1 END, population DESC
            LIMIT 1
            """, nativeQuery = true)
    Optional<String> findTimezoneByCityName(@Param("name") String name,
                                            @Param("countryCode") String countryCode);

    /**
     * Fuseau principal d'un pays : celui de sa ville la plus peuplée (Toronto pour CA,
     * New York pour US). Repli quand la ville du trajet est absente du référentiel.
     */
    @Query(value = """
            SELECT timezone FROM cities
            WHERE country_code = :countryCode AND timezone IS NOT NULL
            ORDER BY population DESC
            LIMIT 1
            """, nativeQuery = true)
    Optional<String> findMainTimezoneByCountryCode(@Param("countryCode") String countryCode);

    /** Nombre de fuseaux distincts des villes d'un pays du référentiel (plusieurs : États-Unis, Canada, RD Congo...). */
    @Query(value = "SELECT COUNT(DISTINCT timezone) FROM cities WHERE country_code = :countryCode "
            + "AND timezone IS NOT NULL", nativeQuery = true)
    long countTimezonesByCountryCode(@Param("countryCode") String countryCode);

    /**
     * Recherche admin des trajets : ville de départ ou d'arrivée, ou nom du voyageur
     * ({@code like} déjà en minuscules et encadré de %). Plus récents d'abord.
     */
    @org.springframework.data.jpa.repository.Query("""
            SELECT a FROM AnnouncementEntity a
            WHERE LOWER(a.departureCity) LIKE :like OR LOWER(a.arrivalCity) LIKE :like
               OR a.travelerId IN (SELECT u.id FROM com.yadony.api.auth.UserEntity u
                    WHERE LOWER(CONCAT(COALESCE(u.firstName, ''), ' ', COALESCE(u.lastName, ''))) LIKE :like)
            ORDER BY a.createdAt DESC
            """)
    org.springframework.data.domain.Page<AnnouncementEntity> searchAdmin(
            @org.springframework.data.repository.query.Param("like") String like,
            org.springframework.data.domain.Pageable pageable);

    /**
     * {@link #searchAdmin} restreinte aux modes donnés (filtre « mode » du back-office ; la route
     * passe CAR et BUS ensemble, voir {@link TransportMode#acceptedBy}).
     */
    @org.springframework.data.jpa.repository.Query("""
            SELECT a FROM AnnouncementEntity a
            WHERE a.transportMode IN :modes
              AND (LOWER(a.departureCity) LIKE :like OR LOWER(a.arrivalCity) LIKE :like
                   OR a.travelerId IN (SELECT u.id FROM com.yadony.api.auth.UserEntity u
                        WHERE LOWER(CONCAT(COALESCE(u.firstName, ''), ' ', COALESCE(u.lastName, ''))) LIKE :like))
            ORDER BY a.createdAt DESC
            """)
    org.springframework.data.domain.Page<AnnouncementEntity> searchAdminByModes(
            @org.springframework.data.repository.query.Param("like") String like,
            @org.springframework.data.repository.query.Param("modes") java.util.Collection<TransportMode> modes,
            org.springframework.data.domain.Pageable pageable);

    /** Dernier réglage de l'option « Je reçois des achats en ligne » d'une série, d'une récurrence, d'un voyageur. */
    Optional<AnnouncementEntity> findFirstBySeriesIdAndShoppingOptionAtIsNotNullOrderByShoppingOptionAtDesc(
            UUID seriesId);

    Optional<AnnouncementEntity> findFirstBySourceRecurrenceIdAndShoppingOptionAtIsNotNullOrderByShoppingOptionAtDesc(
            UUID sourceRecurrenceId);

    Optional<AnnouncementEntity> findFirstByTravelerIdAndShoppingOptionAtIsNotNullOrderByShoppingOptionAtDesc(
            UUID travelerId);

    /**
     * RGPD, compte supprimé : le nom, le numéro et l'adresse où il recevait des achats quittent tous ses trajets,
     * supprimés en douceur compris (requête native : le filtre {@code deleted_at} de l'entité ne s'y applique pas).
     */
    @org.springframework.data.jpa.repository.Modifying
    @Query(value = """
            UPDATE announcements
            SET shopping_enabled = FALSE, shopping_pickup_address_id = NULL, shopping_recipient_name = NULL,
                shopping_phone = NULL, shopping_option_at = NULL
            WHERE traveler_id = :travelerId AND shopping_option_at IS NOT NULL
            """, nativeQuery = true)
    int clearShoppingOptions(@Param("travelerId") UUID travelerId);
}
