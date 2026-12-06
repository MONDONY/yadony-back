package com.yadony.api.externalparcels.events;

import java.util.List;
import java.util.UUID;

/**
 * La question « Avez-vous livré le colis de X ? » d'un colis hors Yadony arrivé est due : {@code notifications/}
 * pousse chaque destinataire (créateur du trajet et porteur, jamais un magasinier) après le commit. Publié une seule
 * fois par échéance par {@code ExternalDeliveryQuestionScheduler}.
 *
 * @param senderFirstName prénom de l'expéditeur (jamais son nom complet ni son téléphone) ; nul s'il n'est pas connu
 * @param recipientUserIds comptes à prévenir, sans doublon
 */
public record ExternalDeliveryQuestionEvent(UUID parcelId, UUID announcementId, String trackingNumber,
                                            String senderFirstName, List<UUID> recipientUserIds) {
}
