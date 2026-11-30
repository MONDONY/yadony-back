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
 */
public record StoreParcelResponse(UUID bidId, String trackingNumber, String content, BigDecimal weightKg,
                                  String senderShortName, String recipientShortName, String status,
                                  LocalDate departureDate, String routeLabel, boolean canNotifyRecipient) {}
