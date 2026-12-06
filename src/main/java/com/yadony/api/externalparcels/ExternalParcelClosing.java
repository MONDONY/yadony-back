package com.yadony.api.externalparcels;

import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * Instant de clôture d'un colis (livré, rendu ou annulé), source unique des deux délais qui en dépendent : la fenêtre
 * de « Ajouter à mes colis » ({@link MyExternalParcelsService}) et la rétention avant anonymisation
 * ({@link ExternalParcelRetentionJob}).
 *
 * <p>Instant : celui de la dernière étape {@code DELIVERED} / {@code RETURNED} / {@code CANCELLED} (la table des
 * étapes), à défaut {@code delivered_at}, à défaut {@code updated_at}. Pas {@code updated_at} d'abord : un
 * rattachement le ferait avancer et prolongerait les délais à chaque essai.
 */
@Component
class ExternalParcelClosing {

    private final ExternalParcelEventRepository events;

    ExternalParcelClosing(ExternalParcelEventRepository events) {
        this.events = events;
    }

    /** Instant de clôture d'un colis clos ({@code DELIVERED}, {@code RETURNED} ou {@code CANCELLED}). */
    LocalDateTime closedAt(ExternalParcelEntity parcel) {
        ExternalParcelEventType closing = ExternalParcelEventType.valueOf(parcel.getStatus().name());
        return events.findFirstByExternalParcelIdAndTypeOrderByOccurredAtDesc(parcel.getId(), closing)
                .map(ExternalParcelEventEntity::getOccurredAt)
                .orElseGet(() -> parcel.getStatus() == ExternalParcelStatus.DELIVERED
                        && parcel.getDeliveredAt() != null ? parcel.getDeliveredAt() : parcel.getUpdatedAt());
    }
}
