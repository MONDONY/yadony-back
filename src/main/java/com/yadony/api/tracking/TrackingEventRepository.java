package com.yadony.api.tracking;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TrackingEventRepository extends JpaRepository<TrackingEventEntity, UUID> {

    List<TrackingEventEntity> findByBidIdOrderByScannedAtAsc(UUID bidId);

    List<TrackingEventEntity> findByBidIdInOrderByScannedAtDesc(List<UUID> bidIds);

    List<TrackingEventEntity> findByBidIdInAndEventType(java.util.Collection<UUID> bidIds, TrackingEventType eventType);

    /**
     * Photos vivantes (non purgées) des étapes de ce type sur ces colis, les plus récentes d'abord. Une seule requête
     * pour toute la file des avis : l'appelant retient, par demande, la première photo d'un de ses colis.
     */
    @Query("SELECT e FROM TrackingEventEntity e WHERE e.bidId IN :bidIds AND e.eventType = :eventType "
            + "AND e.photoUrl IS NOT NULL AND e.photoPurgedAt IS NULL ORDER BY e.scannedAt DESC, e.id DESC")
    List<TrackingEventEntity> findLivePhotosByBidIdsAndType(@Param("bidIds") java.util.Collection<UUID> bidIds,
                                                            @Param("eventType") TrackingEventType eventType);

    boolean existsByBidIdAndEventType(UUID bidId, TrackingEventType eventType);

    Optional<TrackingEventEntity> findFirstByBidIdAndEventTypeOrderByScannedAtAsc(UUID bidId,
                                                                              TrackingEventType eventType);

    @Query("SELECT DISTINCT e.bidId FROM TrackingEventEntity e WHERE e.photoUrl IS NOT NULL AND e.photoPurgedAt IS NULL")
    List<UUID> findBidIdsWithLivePhotos();

    @Query("SELECT e FROM TrackingEventEntity e WHERE e.bidId = :bidId AND e.photoUrl IS NOT NULL AND e.photoPurgedAt IS NULL")
    List<TrackingEventEntity> findLivePhotosByBidId(@Param("bidId") UUID bidId);

    /**
     * Rapprochement R2 : photos de scan non purgées dont la valeur désigne une clé du préfixe
     * (clé brute ou URL héritée contenant « /prefix »), filtrées ensuite par MediaKeys.
     */
    @Query("SELECT e.photoUrl FROM TrackingEventEntity e WHERE e.photoPurgedAt IS NULL "
            + "AND (e.photoUrl LIKE CONCAT(:prefix, '%') OR e.photoUrl LIKE CONCAT('%/', :prefix, '%'))")
    List<String> findLivePhotoValuesMatching(@Param("prefix") String prefix);

    /** Une étape faite à un magasin, avec le numéro de suivi du colis (journal du guichet). */
    interface StoreJournalRow {
        LocalDateTime getScannedAt();

        UUID getBidId();

        String getTrackingNumber();

        TrackingEventType getStep();

        UUID getActorId();
    }

    /**
     * Étapes faites à ce magasin ({@code store_id} : le magasin où le geste a eu lieu, V416) entre {@code from} (inclus)
     * et {@code to} (exclu, UTC), les plus récentes d'abord. Lu par {@link BidEventsAtStoreAdapter}.
     */
    @Query("SELECT t.scannedAt AS scannedAt, t.bidId AS bidId, b.trackingNumber AS trackingNumber, "
            + "t.eventType AS step, t.actorId AS actorId FROM TrackingEventEntity t "
            + "JOIN BidEntity b ON b.id = t.bidId "
            + "WHERE t.storeId = :storeId AND t.scannedAt >= :from AND t.scannedAt < :to "
            + "ORDER BY t.scannedAt DESC, t.id DESC")
    List<StoreJournalRow> findStoreJournal(@Param("storeId") UUID storeId, @Param("from") LocalDateTime from,
                                           @Param("to") LocalDateTime to, Pageable pageable);
}
