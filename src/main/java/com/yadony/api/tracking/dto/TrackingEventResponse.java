package com.yadony.api.tracking.dto;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * @param scanMethod {@code QR}, {@code MANUAL} ou null (provenance inconnue)
 * @param eventType  valeur historique lue par les apps déjà installées : {@code TRANSIT} pour {@code STORE_ARRIVAL},
 *                   inchangée pour les autres types
 * @param step       vrai type de l'étape (spec §6, point tranché 7)
 * @param stepLabel  libellé de l'étape dans la langue de la requête (« Au magasin de … », « En route », …)
 * @param actorName  auteur d'une arrivée au magasin en prénom + initiale, servi à l'auteur d'un scan de
 *                   {@code STORE_ARRIVAL} (écran 28 « Colis déjà reçu », avec {@code scannedAt}) ; {@code null}
 *                   ailleurs et toujours pour le porteur (aucun nom de personne, spec §8)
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
        String stepLabel,
        String actorName
) {
    /** Contrat antérieur à {@code step} et {@code stepLabel}. */
    public TrackingEventResponse(UUID id, UUID bidId, String eventType, LocalDateTime scannedAt, BigDecimal gpsLat,
                                 BigDecimal gpsLon, String gpsLabel, String photoUrl, LocalDateTime offlineTimestamp,
                                 LocalDateTime createdAt, String scanMethod, boolean photoPurged) {
        this(id, bidId, eventType, scannedAt, gpsLat, gpsLon, gpsLabel, photoUrl, offlineTimestamp, createdAt,
                scanMethod, photoPurged, eventType, null, null);
    }
}
