package com.yadony.api.shopping.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Corps de {@code PUT /announcements/{id}/shopping-option}.
 *
 * @param enabled         faux : l'option s'éteint, les autres champs sont ignorés et l'ancien réglage gardé
 * @param maxKg           poids maximum d'une commande, facultatif
 * @param pickupAddressId adresse du carnet du voyageur, obligatoire pour allumer l'option
 * @param recipientName   nom écrit sur le colis, obligatoire pour allumer l'option
 * @param phone           numéro que le livreur appellera, au format international, facultatif
 */
public record TripShoppingOptionRequest(
        @NotNull Boolean enabled,
        @DecimalMin("0.5") @DecimalMax("999.99") @Digits(integer = 3, fraction = 2) BigDecimal maxKg,
        UUID pickupAddressId,
        @Size(max = 120) String recipientName,
        @Size(max = 40) String phone) {

    /** Sans le nom, le numéro ni l'adresse : ce corps peut être cité par un journal. */
    @Override
    public String toString() {
        return "TripShoppingOptionRequest[enabled=" + enabled + ", maxKg=" + maxKg + "]";
    }
}
