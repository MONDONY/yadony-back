package com.yadony.api.externalparcels.dto;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Un colis hors Yadony vu par l'équipe du trajet (créateur, porteur, magasiniers) : noms et téléphones des deux
 * parties en clair, nuls une fois les données effacées. Jamais servi à quelqu'un d'extérieur à l'équipe.
 */
public record ExternalParcelResponse(UUID id, UUID announcementId, String trackingNumber, String status,
                                     BigDecimal weightKg, String contentCategory, String photoUrl,
                                     String senderName, String senderPhone, String recipientName,
                                     String recipientPhone, LocalDateTime createdAt, LocalDateTime arrivedAt,
                                     LocalDateTime deliveredAt) {
}
