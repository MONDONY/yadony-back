package com.yadony.api.shopping.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * Une commande passée par l'expéditeur chez le marchand : numéro (facultatif, à ajouter plus tard), montant, date de livraison prévue chez le voyageur,
 * lien de suivi du transporteur (HTTPS) et capture d'écran de la confirmation. {@code captureKey} est une clé produite
 * par le serveur pour cet expéditeur (sous {@code bids/{senderId}/}) : le service la contrôle avant de l'enregistrer.
 * {@code amount} tient sur la colonne {@code NUMERIC(12,2)} ({@code @Digits}), sans quoi la base la refuserait en 500.
 */
public record ShoppingOrderRequest(
        @Size(max = 80) String orderNumber,
        @NotNull @DecimalMin("0.01") @Digits(integer = 10, fraction = 2) BigDecimal amount,
        @NotBlank @Size(min = 3, max = 3) String currency,
        LocalDate expectedDeliveryDate,
        @Size(max = 500) String trackingUrl,
        @Size(max = 300) String captureKey
) {
}
