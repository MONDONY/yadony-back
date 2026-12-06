package com.yadony.api.externalparcels;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface ExternalParcelEventRepository extends JpaRepository<ExternalParcelEventEntity, UUID> {

    List<ExternalParcelEventEntity> findByExternalParcelIdOrderByOccurredAtAsc(UUID externalParcelId);
}
