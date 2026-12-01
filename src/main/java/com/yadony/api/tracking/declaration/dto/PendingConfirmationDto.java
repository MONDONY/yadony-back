package com.yadony.api.tracking.declaration.dto;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Une confirmation ou une question en attente de l'appelant : un {@code kind} correspond à un seul écran de l'app
 * (voir {@code PendingConfirmationsService}). Dates en UTC.
 *
 * @param declarationPhotoUrl photo de la déclaration, URL présignée de courte durée ; vide sans photo
 * @param parcelSummary       contenu et poids, par exemple « Vêtements &amp; tissus · 5 kg »
 */
public record PendingConfirmationDto(UUID declarationId, String kind, UUID bidId, UUID announcementId,
                                     String tripLabel, String counterpartName, String counterpartInitials,
                                     String parcelSummary, String trackingNumber, LocalDateTime declaredAt,
                                     LocalDateTime autoConfirmAt, String declarationPhotoUrl) {
}
