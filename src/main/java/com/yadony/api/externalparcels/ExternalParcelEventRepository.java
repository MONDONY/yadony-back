package com.yadony.api.externalparcels;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ExternalParcelEventRepository extends JpaRepository<ExternalParcelEventEntity, UUID> {

    List<ExternalParcelEventEntity> findByExternalParcelIdOrderByOccurredAtAsc(UUID externalParcelId);

    /** La dernière étape de ce type (instant de clôture d'un colis livré, rendu ou annulé). */
    Optional<ExternalParcelEventEntity> findFirstByExternalParcelIdAndTypeOrderByOccurredAtDesc(
            UUID externalParcelId, ExternalParcelEventType type);
}
