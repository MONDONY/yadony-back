package com.yadony.api.matching.dto;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Fiche d'un colis achat en ligne telle que la lit un participant ({@code BidResponse#shopping}). Ce que voit chaque
 * partie est décidé côté serveur : l'adresse de réception, le nom écrit sur le colis et le téléphone du voyageur ne
 * parviennent à l'expéditeur qu'une fois le colis accepté ({@code ACCEPTED} à {@code ARRIVED}).
 *
 * @param state            étape de la fiche ({@code shopping_parcels.state})
 * @param merchantCode     code du marchand dans le catalogue, null en saisie libre
 * @param consentGiven     le voyageur a donné son adresse de réception et son accord
 * @param receptionAddress adresse de réception chez le voyageur ; null pour l'expéditeur avant l'accord ou après la
 *                         fin du colis, et pour tout lecteur qui n'est pas partie au colis
 * @param orders           commandes passées chez le marchand ; vide pour un lecteur qui n'est pas partie au colis
 * @param reception        réception du colis par le voyageur, null tant qu'il n'a rien déclaré
 * @param deferredAt       moment où le colis a été reporté, null sinon
 */
public record ShoppingView(
        String state,
        String merchantCode,
        String merchantName,
        LocalDate expectedDeliveryDate,
        boolean consentGiven,
        ReceptionAddress receptionAddress,
        List<OrderView> orders,
        ReceptionView reception,
        LocalDateTime deferredAt
) {

    /**
     * Adresse où le marchand livre l'achat. {@code recipientName} est le nom écrit sur le colis ; {@code phone} est le
     * téléphone du voyageur, servi à l'expéditeur seul (null s'il l'a masqué dans ses réglages).
     */
    public record ReceptionAddress(String label, String street, String extra, String postalCode, String city,
                                   String country, String recipientName, String phone) {
    }

    /** Commande chez le marchand ; {@code captureUrl} est l'URL signée (1 h) de la capture de confirmation. */
    public record OrderView(UUID id, String orderNumber, BigDecimal amount, String currency,
                            LocalDate expectedDeliveryDate, String trackingUrl, String captureUrl) {
    }

    /** Réception déclarée par le voyageur ; {@code photoUrls} sont des URL signées (1 h), comme les photos de suivi. */
    public record ReceptionView(LocalDateTime receivedAt, BigDecimal weightKg, List<String> photoUrls,
                                Boolean conform, String problemReason, String problemComment) {
    }
}
