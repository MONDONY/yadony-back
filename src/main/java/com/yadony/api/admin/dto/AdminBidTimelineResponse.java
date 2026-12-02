package com.yadony.api.admin.dto;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

public record AdminBidTimelineResponse(
    UUID bidId,
    List<Entry> entries
) {
    /**
     * Une étape de la vie du colis. {@code label} est un code ({@code DEPART}, {@code BID_ACCEPTED},
     * {@code PAYMENT_CAPTURED}…) que le back-office traduit ; {@code kind} vaut {@code SCAN},
     * {@code PAYMENT} ou {@code EVENT}.
     *
     * @param source     {@code TRACKING}, {@code AUDIT}, {@code PAYMENT} ou {@code BID} (date portée par une entité)
     * @param actorKind  {@code ADMIN}, {@code USER} ou {@code null} (système, inconnu)
     * @param actorLabel e-mail de l'admin ou nom de l'utilisateur
     * @param step       scans seulement : le vrai type de l'étape ({@code DEPART}, {@code TRANSIT},
     *                   {@code STORE_ARRIVAL}, {@code ARRIVEE}), sans la traduction pour les anciennes apps
     * @param storeName  scans seulement : magasin où le geste a eu lieu ; {@code null} sans magasin (étape antérieure
     *                   à V416 ou hors magasin). Jamais son téléphone.
     * @param actorId    scans seulement : auteur du geste (créateur, porteur ou magasinier) ; {@code null} avant V416
     * @param actorDisplayName scans seulement : nom complet de l'auteur, la même règle que {@code actorLabel}
     */
    public record Entry(
        LocalDateTime at,
        String kind,
        String label,
        String detail,
        String photoUrl,
        BigDecimal gpsLat,
        BigDecimal gpsLon,
        String source,
        String actorKind,
        String actorLabel,
        String step,
        String storeName,
        UUID actorId,
        String actorDisplayName
    ) {
        public Entry(LocalDateTime at, String kind, String label, String detail, String photoUrl,
                     BigDecimal gpsLat, BigDecimal gpsLon) {
            this(at, kind, label, detail, photoUrl, gpsLat, gpsLon, null, null, null);
        }

        public Entry(LocalDateTime at, String kind, String label, String detail, String photoUrl,
                     BigDecimal gpsLat, BigDecimal gpsLon, String source, String actorKind, String actorLabel) {
            this(at, kind, label, detail, photoUrl, gpsLat, gpsLon, source, actorKind, actorLabel,
                    null, null, null, null);
        }
    }
}
