package com.yadony.api.company.dto;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Une étape faite par un membre de l'équipe (écran 11) : numéro de suivi, étape, heure et magasin. Jamais de nom de
 * client, de téléphone ni de montant.
 *
 * @param step      vrai type de l'étape ({@code DEPART}, {@code TRANSIT}, {@code STORE_ARRIVAL}, {@code ARRIVEE})
 * @param stepLabel libellé de l'étape dans la langue de la requête
 * @param storeName magasin où l'étape a eu lieu, {@code null} sans magasin
 */
public record MemberActivityResponse(UUID bidId, String trackingNumber, String step, String stepLabel,
                                     LocalDateTime scannedAt, String storeName) {
}
