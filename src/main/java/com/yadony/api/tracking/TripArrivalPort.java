package com.yadony.api.tracking;

import java.util.UUID;

/**
 * « Je suis arrivé » sur un trajet sans magasin d'arrivée (ou drapeau éteint) : l'arrivée du trajet telle que la fait
 * {@code mark-arrived} ({@code AnnouncementService#markArrived}, créateur ou porteur). Implémenté dans
 * {@code matching/}, comme {@link HandoverBlocker} : le suivi n'injecte aucun service d'un autre paquet.
 */
public interface TripArrivalPort {

    /**
     * Marque arrivés les colis partis du trajet ; mêmes contrôles et mêmes erreurs que {@code mark-arrived}.
     *
     * @return nombre de colis passés ARRIVED par cet appel
     */
    int markTripArrived(UUID announcementId, String firebaseUid, String arrivalInstructions);
}
