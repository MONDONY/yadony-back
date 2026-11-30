package com.yadony.api.company.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Un colis dans « Colis du magasin » (spec §8). Jamais de montant ni de téléphone en clair ; les personnes en prénom
 * et initiale seulement. {@code recipientShortName} : seulement sur les lignes du côté arrivée (le magasin de
 * l'appelant est le magasin d'arrivée du trajet), nul côté départ. {@code notifyRecipientUrl} : lien {@code wa.me}
 * avec le message prêt, seulement sur l'onglet « À livrer » et si le destinataire a un numéro ; le numéro n'existe
 * que dans ce lien.
 */
public record StoreParcelResponse(UUID bidId, String trackingNumber, String content, BigDecimal weightKg,
                                  String senderShortName, String recipientShortName, String status,
                                  LocalDate departureDate, String routeLabel, String notifyRecipientUrl) {}
