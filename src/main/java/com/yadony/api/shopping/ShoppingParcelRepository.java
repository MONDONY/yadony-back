package com.yadony.api.shopping;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ShoppingParcelRepository extends JpaRepository<ShoppingParcelEntity, UUID> {

    /** Le colis d'achat en ligne de l'offre (au plus un vivant). */
    Optional<ShoppingParcelEntity> findByBidId(UUID bidId);

    /** L'offre a-t-elle une fiche vivante (achat en ligne) ? Lecture seule, sans charger l'entité. */
    boolean existsByBidId(UUID bidId);

    /** Un carton orphelin a-t-il été signalé sur cette offre après {@code after} (délai de retrait en cours) ? */
    boolean existsByBidIdAndStrayArrivalAtAfter(UUID bidId, LocalDateTime after);

    /**
     * Listes de clés de photos de réception (séparées par des virgules) non encore purgées, colis supprimés
     * logiquement compris : native pour contourner le {@code @Where} de l'entité. Le tri par préfixe se fait côté appelant.
     */
    @Query(value = "SELECT received_photo_keys FROM shopping_parcels WHERE received_photo_keys IS NOT NULL "
            + "AND photos_purged_at IS NULL", nativeQuery = true)
    List<String> findReceivedPhotoKeyListsIncludingDeleted();

    /**
     * Listes de clés de photos du carton arrivé après l'annulation, même règle que les photos de réception mais avec
     * leur propre marqueur ({@code stray_photos_purged_at}) : la purge des unes ne libère jamais les autres.
     */
    @Query(value = "SELECT stray_photo_keys FROM shopping_parcels WHERE stray_photo_keys IS NOT NULL "
            + "AND stray_photos_purged_at IS NULL", nativeQuery = true)
    List<String> findStrayPhotoKeyListsIncludingDeleted();

    /**
     * Captures du panier (V433) non encore purgées sous {@code prefix}, colis supprimés logiquement compris : native
     * pour contourner le {@code @Where} de l'entité.
     */
    @Query(value = "SELECT cart_capture_key FROM shopping_parcels WHERE cart_capture_key LIKE CONCAT(:prefix, '%') "
            + "AND cart_capture_purged_at IS NULL", nativeQuery = true)
    List<String> findCartCaptureKeysUnderIncludingDeleted(@Param("prefix") String prefix);

    /**
     * L'offre a-t-elle été supprimée en douceur (paiement abandonné, reprise) au plus tard à {@code cutoff} ? Lue en
     * natif : {@code BidEntity} porte un {@code @Where} et {@code findById} ne la voit plus. La comparaison se fait en
     * base, sans relire la date ({@code bids.deleted_at} est {@code TIMESTAMP WITH TIME ZONE}). Faux pour une offre
     * vivante ou absente.
     */
    @Query(value = "SELECT COUNT(*) > 0 FROM bids WHERE id = :bidId AND deleted_at IS NOT NULL "
            + "AND deleted_at <= :cutoff", nativeQuery = true)
    boolean isBidSoftDeletedBefore(@Param("bidId") UUID bidId, @Param("cutoff") LocalDateTime cutoff);

    /**
     * Une autre demande vivante (fiche et offre non supprimées) porte-t-elle déjà cette capture du panier ? Une capture
     * ne sert qu'à une demande vivante : sa purge, à la fin de l'une, effacerait l'image que l'autre affiche.
     */
    @Query("SELECT COUNT(p) > 0 FROM ShoppingParcelEntity p, BidEntity b WHERE b.id = p.bidId "
            + "AND p.cartCaptureKey = :key AND p.bidId <> :bidId AND b.deletedAt IS NULL")
    boolean existsLiveCartCaptureOnOtherBid(@Param("key") String key, @Param("bidId") UUID bidId);

    /**
     * Une autre fiche vivante porte-t-elle encore cette capture du panier, non purgée ? Cas d'une demande refaite avec
     * la même capture après un paiement abandonné : l'objet R2 reste à elle, la fiche abandonnée est seulement marquée.
     */
    @Query("SELECT COUNT(p) > 0 FROM ShoppingParcelEntity p WHERE p.cartCaptureKey = :key AND p.bidId <> :bidId "
            + "AND p.cartCapturePurgedAt IS NULL")
    boolean existsUnpurgedCartCaptureOnOtherBid(@Param("key") String key, @Param("bidId") UUID bidId);

    /**
     * Colis vivants (suppression logique exclue : leurs fichiers restent revendiqués) qui portent encore des fichiers
     * non purgés : photos de réception, du carton orphelin, ou capture du panier. Ordre stable.
     */
    @Query("SELECT p.bidId FROM ShoppingParcelEntity p "
            + "WHERE (p.receivedPhotoKeys IS NOT NULL AND p.receivedPhotoKeys <> '' AND p.photosPurgedAt IS NULL) "
            + "OR (p.strayPhotoKeys IS NOT NULL AND p.strayPhotoKeys <> '' AND p.strayPhotosPurgedAt IS NULL) "
            + "OR (p.cartCaptureKey IS NOT NULL AND p.cartCaptureKey <> '' AND p.cartCapturePurgedAt IS NULL) "
            + "ORDER BY p.bidId")
    List<UUID> findBidIdsWithLivePhotos();

    /**
     * Pose {@code address_revealed_at} si la fiche n'a pas encore été révélée à l'expéditeur : 1 pour le seul appel qui
     * l'a posé, 0 pour tous les autres, y compris deux lectures simultanées (la base arbitre). Mise à jour en bloc :
     * elle ne touche ni le contexte de persistance ni {@code updated_at}, et ne se redéclenche jamais.
     */
    @Modifying
    @Query("UPDATE ShoppingParcelEntity p SET p.addressRevealedAt = :at "
            + "WHERE p.id = :id AND p.addressRevealedAt IS NULL")
    int markAddressRevealed(@Param("id") UUID id, @Param("at") LocalDateTime at);

    /** Colis à reporter (rattrapage) : identifiant du colis et de son trajet parti. */
    interface DeferralCandidate {
        UUID getBidId();
        UUID getAnnouncementId();
    }

    /**
     * Colis achat en ligne {@code ACCEPTED} d'un trajet parti ({@code IN_PROGRESS} ou {@code COMPLETED}), pas encore
     * remis ni clos, qui ne sont pas reportés pour ce trajet : {@code deferred_at} absent, ou trajet d'origine absent ou
     * autre (réception faite entre l'heure de départ et la bascule du trajet). Ordre stable, borné par {@code page}.
     */
    @Query("SELECT b.id AS bidId, b.announcementId AS announcementId "
            + "FROM ShoppingParcelEntity p, BidEntity b, AnnouncementEntity a "
            + "WHERE b.id = p.bidId AND a.id = b.announcementId "
            + "AND b.status = com.yadony.api.matching.BidStatus.ACCEPTED "
            + "AND b.parcelKind = com.yadony.api.matching.ParcelKind.SHOPPING "
            + "AND a.status IN (com.yadony.api.matching.AnnouncementStatus.IN_PROGRESS, "
            + "com.yadony.api.matching.AnnouncementStatus.COMPLETED) "
            + "AND p.state NOT IN (com.yadony.api.shopping.ShoppingParcelState.RECEIVED, "
            + "com.yadony.api.shopping.ShoppingParcelState.CLOSED) "
            + "AND (p.deferredAt IS NULL OR p.originAnnouncementId IS NULL "
            + "OR p.originAnnouncementId <> b.announcementId) "
            + "ORDER BY b.id")
    List<DeferralCandidate> findDeferralCandidates(Pageable page);

    /**
     * Trajets {@code IN_PROGRESS} qui portent au moins un colis en vol et dont TOUS les colis en vol sont des achats en
     * ligne acceptés et reportés : leur fin ne dépend plus de rien d'autre côté colis Yadony (les colis hors Yadony
     * sont jugés par le contrôle de fin lui-même). {@code inFlight} : {@code BidStatus.IN_FLIGHT}.
     */
    @Query("SELECT a.id FROM AnnouncementEntity a WHERE a.status = com.yadony.api.matching.AnnouncementStatus.IN_PROGRESS "
            + "AND EXISTS (SELECT 1 FROM BidEntity b WHERE b.announcementId = a.id "
            + "AND b.status IN :inFlight) "
            + "AND NOT EXISTS (SELECT 1 FROM BidEntity b2 WHERE b2.announcementId = a.id "
            + "AND b2.status IN :inFlight "
            + "AND NOT (b2.status = com.yadony.api.matching.BidStatus.ACCEPTED "
            + "AND b2.parcelKind = com.yadony.api.matching.ParcelKind.SHOPPING "
            + "AND EXISTS (SELECT 1 FROM ShoppingParcelEntity sp WHERE sp.bidId = b2.id "
            + "AND sp.deletedAt IS NULL AND sp.deferredAt IS NOT NULL))) "
            + "ORDER BY a.id")
    List<UUID> findTripsHeldOnlyByDeferredParcels(@Param("inFlight") java.util.Collection<com.yadony.api.matching.BidStatus> inFlight,
                                                  Pageable page);

    /**
     * Colis achat en ligne {@code ACCEPTED}, ni reçu ni reporté, sur un trajet encore à venir ({@code ACTIVE} ou
     * {@code FULL}), dont le rappel J-1 n'est pas parti (le J-1 part toujours après le J-2, ou le remplace) et dont la
     * date de départ tient dans {@code [from, to]} : présélection par jour, l'heure exacte est jugée par le service.
     * Le colis n'est jamais fermé à l'annulation : le statut de l'offre est filtré ici. Ordre stable, borné par
     * {@code page}.
     */
    @Query("SELECT b.id FROM ShoppingParcelEntity p, BidEntity b, AnnouncementEntity a "
            + "WHERE b.id = p.bidId AND a.id = b.announcementId "
            + "AND b.status = com.yadony.api.matching.BidStatus.ACCEPTED "
            + "AND b.parcelKind = com.yadony.api.matching.ParcelKind.SHOPPING "
            + "AND a.status IN (com.yadony.api.matching.AnnouncementStatus.ACTIVE, "
            + "com.yadony.api.matching.AnnouncementStatus.FULL) "
            + "AND p.receivedAt IS NULL AND p.deferredAt IS NULL AND p.reminderD1SentAt IS NULL "
            + "AND a.departureDate BETWEEN :from AND :to "
            + "ORDER BY b.id")
    List<UUID> findReminderCandidates(@Param("from") java.time.LocalDate from, @Param("to") java.time.LocalDate to,
                                      Pageable page);

    /** Réserve le rappel J-2 : 1 pour le seul appel qui l'a posé, 0 si un autre l'a déjà fait. */
    @Modifying
    @Query("UPDATE ShoppingParcelEntity p SET p.reminderD2SentAt = :at "
            + "WHERE p.id = :id AND p.reminderD2SentAt IS NULL")
    int claimReminderD2(@Param("id") UUID id, @Param("at") LocalDateTime at);

    /**
     * Réserve le rappel J-1 (1 ou 0, comme {@link #claimReminderD2}) et marque aussi le J-2 comme envoyé : un colis vu
     * pour la première fois dans les dernières 24 h ne reçoit jamais un J-2 en retard.
     */
    @Modifying
    @Query("UPDATE ShoppingParcelEntity p SET p.reminderD1SentAt = :at, "
            + "p.reminderD2SentAt = COALESCE(p.reminderD2SentAt, :at) "
            + "WHERE p.id = :id AND p.reminderD1SentAt IS NULL")
    int claimReminderD1(@Param("id") UUID id, @Param("at") LocalDateTime at);

    /**
     * Demandes d'achat en ligne envoyées avant {@code cutoff}, sans première réponse du voyageur
     * ({@code ShoppingReplyRules.awaitingFirstReply}), sur un trajet encore à venir, jamais relancées. Ordre stable,
     * borné par {@code page} ; l'heure de départ exacte est jugée par le service.
     */
    @Query("SELECT b.id FROM ShoppingParcelEntity p, BidEntity b, AnnouncementEntity a "
            + "WHERE b.id = p.bidId AND a.id = b.announcementId "
            + "AND b.status = com.yadony.api.matching.BidStatus.NEGOTIATING "
            + "AND b.parcelKind = com.yadony.api.matching.ParcelKind.SHOPPING "
            + "AND b.negotiationRound <= 1 AND b.createdAt <= :cutoff "
            + "AND a.status IN (com.yadony.api.matching.AnnouncementStatus.ACTIVE, "
            + "com.yadony.api.matching.AnnouncementStatus.FULL) "
            + "AND p.replyOverdueNotifiedAt IS NULL "
            + "ORDER BY b.createdAt, b.id")
    List<UUID> findReplyOverdueCandidates(@Param("cutoff") LocalDateTime cutoff, Pageable page);

    /**
     * Réserve la relance de première réponse : 1 pour le seul appel qui l'a posée, 0 si un autre l'a déjà fait ou si le
     * voyageur a répondu entre la lecture et cet instant (accord, refus, autre prix).
     */
    @Modifying
    @Query("UPDATE ShoppingParcelEntity p SET p.replyOverdueNotifiedAt = :at "
            + "WHERE p.id = :id AND p.replyOverdueNotifiedAt IS NULL "
            + "AND EXISTS (SELECT 1 FROM BidEntity b WHERE b.id = p.bidId "
            + "AND b.status = com.yadony.api.matching.BidStatus.NEGOTIATING AND b.negotiationRound <= 1)")
    int claimReplyOverdue(@Param("id") UUID id, @Param("at") LocalDateTime at);

    /**
     * Offres achat en ligne {@code ACCEPTED} dont le colis est reporté ({@code deferred_at}, la vérité du report, quel
     * que soit l'état) avant {@code cutoff}. Le colis n'est pas fermé à l'annulation : le statut de l'offre est filtré
     * ici, ce qui rend la tâche idempotente. Ordre stable, borné par {@code page}.
     */
    @Query("SELECT b.id FROM ShoppingParcelEntity p, BidEntity b "
            + "WHERE b.id = p.bidId "
            + "AND b.status = com.yadony.api.matching.BidStatus.ACCEPTED "
            + "AND b.parcelKind = com.yadony.api.matching.ParcelKind.SHOPPING "
            + "AND p.deferredAt IS NOT NULL AND p.deferredAt < :cutoff "
            + "ORDER BY b.id")
    List<UUID> findExpiredDeferralBidIds(@Param("cutoff") LocalDateTime cutoff, Pageable page);

    /**
     * RGPD : efface l'adresse, le nom et le numéro de réception des achats dont le voyageur a supprimé son compte : tout
     * de suite si l'adresse n'a jamais été montrée au client ou si le colis est livré, sinon quand le compte est supprimé
     * depuis {@code cutoff}. Native : fiches, offres et trajets supprimés en douceur compris. Rend le nombre de fiches vidées.
     */
    @Modifying
    @Query(value = """
            UPDATE shopping_parcels
            SET reception_label = NULL, reception_street = NULL, reception_extra = NULL, reception_postal_code = NULL,
                reception_city = NULL, reception_country = NULL, reception_recipient_name = NULL,
                reception_phone = NULL
            WHERE (reception_street IS NOT NULL OR reception_recipient_name IS NOT NULL OR reception_phone IS NOT NULL)
              AND EXISTS (
                SELECT 1 FROM bids b
                JOIN announcements a ON a.id = b.announcement_id
                JOIN users u ON u.id = a.traveler_id
                WHERE b.id = shopping_parcels.bid_id AND u.deleted_at IS NOT NULL
                  AND (shopping_parcels.address_revealed_at IS NULL OR b.status = 'COMPLETED'
                       OR u.deleted_at < :cutoff))
            """, nativeQuery = true)
    int eraseReceptionOfDeletedTravelers(@Param("cutoff") LocalDateTime cutoff);
}
