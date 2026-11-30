package com.yadony.api.tracking.dto;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * @param scanMethod {@code QR}, {@code MANUAL} ou null (provenance inconnue)
 * @param eventType  valeur historique lue par les apps déjà installées (inchangée pour DEPART et TRANSIT)
 * @param step       vrai type de l'étape (spec §6, point tranché 7)
 * @param stepLabel  libellé de l'étape dans la langue de la requête (« Au magasin de … », « En route », …)
 */
public record TrackingEventResponse(
        UUID id,
        UUID bidId,
        String eventType,
        LocalDateTime scannedAt,
        BigDecimal gpsLat,
        BigDecimal gpsLon,
        String gpsLabel,
        String photoUrl,
        LocalDateTime offlineTimestamp,
        LocalDateTime createdAt,
        String scanMethod,
        boolean photoPurged,
        String step,
        String stepLabel
) {
    /** Contrat antérieur à {@code step} et {@code stepLabel}. */
    public TrackingEventResponse(UUID id, UUID bidId, String eventType, LocalDateTime scannedAt, BigDecimal gpsLat,
                                 BigDecimal gpsLon, String gpsLabel, String photoUrl, LocalDateTime offlineTimestamp,
                                 LocalDateTime createdAt, String scanMethod, boolean photoPurged) {
        this(id, bidId, eventType, scannedAt, gpsLat, gpsLon, gpsLabel, photoUrl, offlineTimestamp, createdAt,
                scanMethod, photoPurged, eventType, null);
    }
}
