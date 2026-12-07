package com.yadony.api.externalparcels.events;

import java.util.UUID;

/**
 * Un colis hors Yadony vient d'être clos (livré, rendu à l'expéditeur ou annulé). Publié par
 * {@code ExternalParcelService} pour chaque colis, qu'il ait ou non un compte rattaché ; écouté après le commit par
 * {@code matching/AnnouncementCompletionListener}, qui termine le trajet parti dont plus aucun colis, Yadony ou hors
 * Yadony, n'est en route : un colis hors Yadony vivant garde le trajet « En cours ».
 */
public record ExternalParcelClosedEvent(UUID announcementId, UUID parcelId) {
}
