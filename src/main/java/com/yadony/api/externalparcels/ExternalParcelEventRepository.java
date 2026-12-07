package com.yadony.api.externalparcels;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ExternalParcelEventRepository extends JpaRepository<ExternalParcelEventEntity, UUID> {

    List<ExternalParcelEventEntity> findByExternalParcelIdOrderByOccurredAtAsc(UUID externalParcelId);

    /** La dernière étape de ce type (instant de clôture d'un colis livré, rendu ou annulé). */
    Optional<ExternalParcelEventEntity> findFirstByExternalParcelIdAndTypeOrderByOccurredAtDesc(
            UUID externalParcelId, ExternalParcelEventType type);

    /** Une étape du journal d'un magasin, avec le numéro de suivi du colis. */
    interface JournalRow {
        LocalDateTime getOccurredAt();

        UUID getParcelId();

        String getTrackingNumber();

        ExternalParcelEventType getType();

        UUID getActorId();
    }

    /**
     * Étapes faites à ce magasin ({@code store_id} de l'étape : le magasin du côté du trajet où le geste a eu lieu, pour
     * la société comme pour un magasinier) entre {@code from} (inclus) et {@code to} (exclu, UTC), les plus récentes
     * d'abord.
     */
    @Query("SELECT e.occurredAt AS occurredAt, e.externalParcelId AS parcelId, p.trackingNumber AS trackingNumber, "
            + "e.type AS type, e.actorId AS actorId FROM ExternalParcelEventEntity e "
            + "JOIN ExternalParcelEntity p ON p.id = e.externalParcelId "
            + "WHERE e.storeId = :storeId AND e.occurredAt >= :from AND e.occurredAt < :to "
            + "ORDER BY e.occurredAt DESC, e.id DESC")
    List<JournalRow> findJournal(@Param("storeId") UUID storeId, @Param("from") LocalDateTime from,
                                 @Param("to") LocalDateTime to, Pageable pageable);
}
