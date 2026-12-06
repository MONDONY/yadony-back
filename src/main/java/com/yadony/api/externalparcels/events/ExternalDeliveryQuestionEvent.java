package com.yadony.api.externalparcels.events;

import java.util.List;
import java.util.UUID;

/**
 * Des colis hors Yadony arrivés sur un trajet attendent la réponse « livré ? » : {@code notifications/} envoie un seul
 * push par destinataire (créateur du trajet et porteur, jamais un magasinier) après le commit, « N colis à confirmer
 * pour votre trajet vers X ». Publié une seule fois par trajet et par passage de {@code ExternalDeliveryQuestionScheduler},
 * chaque colis compté une seule fois par échéance.
 *
 * @param arrivalCity      ville d'arrivée du trajet ; nulle si elle n'est pas connue
 * @param parcelIds        colis à confirmer de ce trajet, au moins un
 * @param recipientUserIds comptes à prévenir, sans doublon
 */
public record ExternalDeliveryQuestionEvent(UUID announcementId, String arrivalCity, List<UUID> parcelIds,
                                            List<UUID> recipientUserIds) {
}
