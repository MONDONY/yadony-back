package com.yadony.api.company.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Un colis dans « Colis du magasin » (spec §8). Jamais de montant ni de téléphone en clair ; les personnes en prénom
 * et initiale seulement. {@code recipientShortName} : seulement sur les lignes du côté arrivée (le magasin de
 * l'appelant est le magasin d'arrivée du trajet), nul côté départ et pour un destinataire qui a refusé le colis.
 * {@code canNotifyRecipient} : vrai seulement sur « À livrer », pour un destinataire sans compte rattaché qui a répondu
 * et avec un numéro ; le lien WhatsApp lui-même s'obtient par {@code GET .../parcels/{bidId}/notify-link}.
 * {@code side} : côté du magasin pour ce colis, {@code DEPARTURE} (attendu ou reçu au magasin de départ, pas encore
 * remis au voyageur) ou {@code ARRIVAL}. {@code announcementId} : trajet du colis. {@code tripParcelCount} : côté départ
 * seulement (absent côté arrivée), colis du même trajet encore au magasin de départ sans étape TRANSIT, ceux que remet
 * le lot « Remettre les N colis » ({@code POST /tracking/announcements/{id}/handover-to-carrier}) ; 0 s'il n'y en a aucun.
 */
public record StoreParcelResponse(UUID bidId, String trackingNumber, String content, BigDecimal weightKg,
                                  String senderShortName, String recipientShortName, String status,
                                  LocalDate departureDate, String routeLabel, boolean canNotifyRecipient,
                                  String side, UUID announcementId, Integer tripParcelCount) {}
