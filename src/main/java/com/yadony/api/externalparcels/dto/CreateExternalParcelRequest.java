package com.yadony.api.externalparcels.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

/**
 * Colis confié hors Yadony : photo déjà téléversée ({@code POST /external-parcels/photos}), poids, nature, et les
 * deux parties. Les téléphones sont lus en E.164, ou avec l'indicatif du pays du trajet (départ pour l'expéditeur,
 * arrivée pour le destinataire).
 */
public record CreateExternalParcelRequest(
        @NotBlank @Size(max = 500) String photoKey,
        @NotNull @DecimalMin("0.1") @Digits(integer = 4, fraction = 2) BigDecimal weightKg,
        @NotBlank @Size(max = 40) String contentCategory,
        @NotBlank @Size(max = 80) String senderName,
        @NotBlank @Size(max = 32) String senderPhone,
        @NotBlank @Size(max = 80) String recipientName,
        @NotBlank @Size(max = 32) String recipientPhone) {
}
