package com.yadony.api.externalparcels;

import com.yadony.api.common.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import org.hibernate.annotations.Where;

import java.time.LocalDateTime;
import java.util.UUID;

/** Une étape de l'historique d'un colis hors Yadony : qui, où (magasin éventuel) et quand. */
@Entity
@Table(name = "external_parcel_events")
@Where(clause = "deleted_at IS NULL")
public class ExternalParcelEventEntity extends BaseEntity {

    @Column(name = "external_parcel_id", nullable = false, updatable = false)
    private UUID externalParcelId;

    @Enumerated(EnumType.STRING)
    @Column(name = "type", nullable = false, length = 24, updatable = false)
    private ExternalParcelEventType type;

    @Column(name = "actor_id", updatable = false)
    private UUID actorId;

    @Column(name = "store_id", updatable = false)
    private UUID storeId;

    @Column(name = "occurred_at", nullable = false, updatable = false)
    private LocalDateTime occurredAt;

    protected ExternalParcelEventEntity() {
        // Hibernate
    }

    public ExternalParcelEventEntity(UUID externalParcelId, ExternalParcelEventType type, UUID actorId, UUID storeId,
                                     LocalDateTime occurredAt) {
        this.externalParcelId = externalParcelId;
        this.type = type;
        this.actorId = actorId;
        this.storeId = storeId;
        this.occurredAt = occurredAt;
    }

    public UUID getExternalParcelId() { return externalParcelId; }

    public ExternalParcelEventType getType() { return type; }

    public UUID getActorId() { return actorId; }

    public UUID getStoreId() { return storeId; }

    public LocalDateTime getOccurredAt() { return occurredAt; }
}
