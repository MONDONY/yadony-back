package com.yadony.api.externalparcels.events;

import java.util.UUID;

/**
 * Une étape d'un colis hors Yadony vient d'être enregistrée ; publié seulement si au moins un compte Yadony est
 * rattaché au colis (expéditeur ou destinataire, ids nuls sinon). {@code notifications/} prévient chaque compte
 * rattaché après le commit. Aucun nom ni téléphone : le numéro {@code DON-…} suffit au texte.
 *
 * @param step étape, une des constantes ci-dessous (clé {@code notification.external-parcel-<step>})
 */
public record ExternalParcelStepEvent(UUID parcelId, String trackingNumber, String step, UUID senderUserId,
                                      UUID recipientUserId) {

    public static final String HANDED_OVER = "handed-over";
    public static final String ARRIVED = "arrived";
    public static final String DELIVERED = "delivered";
    public static final String RETURNED = "returned";
    public static final String CANCELLED = "cancelled";
}
