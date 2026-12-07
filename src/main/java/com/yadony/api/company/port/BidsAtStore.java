package com.yadony.api.company.port;

import java.util.Optional;
import java.util.UUID;

/**
 * Les colis Yadony (offres) vus depuis {@code company/} pour la recherche du guichet : lecture seule. Implémenté dans
 * {@code tracking/} ({@code BidsAtStoreAdapter}), qui lit déjà les offres et les étapes du suivi : {@code company/}
 * n'injecte aucun service de ce paquet.
 */
public interface BidsAtStore {

    /**
     * Un colis Yadony et son trajet. {@code companyId} : la société qui a créé le trajet. {@code departed} : l'étape
     * TRANSIT (remise au voyageur) existe. {@code receivedAtArrivalStore} : l'étape STORE_ARRIVAL (reçu au magasin
     * d'arrivée) existe. Personnes en prénom et initiale ; {@code recipientShortName} est nul si le destinataire a
     * refusé le colis ou n'est pas renseigné, c'est à l'appelant de ne le montrer que côté arrivée.
     */
    record BidAtStore(UUID bidId, String trackingNumber, String status, UUID announcementId, UUID companyId,
                      UUID departureStoreId, UUID arrivalStoreId, String routeLabel, String senderShortName,
                      String recipientShortName, boolean departed, boolean receivedAtArrivalStore) {}

    /** Le colis de cet identifiant (celui du chemin {@code /tracking/{id}/scan} du QR), quel que soit son magasin. */
    Optional<BidAtStore> byId(UUID bidId);

    /** Le colis de ce numéro de suivi au format enregistré ({@code DON-XXXXXXXX}). */
    Optional<BidAtStore> byTrackingNumber(String normalized);
}
