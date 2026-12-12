package com.yadony.api.matching.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;

/**
 * Bloc facultatif d'une création de colis : sa présence fait du colis un colis achat en ligne (shopping). Les règles
 * métier (avion, carte, valeur, délai) sont contrôlées par {@code ShoppingGate#validateCreation}, derrière le drapeau
 * {@code yadony.shopping.enabled}.
 *
 * @param merchantCode         code du marchand dans le catalogue, facultatif (saisie libre sinon)
 * @param merchantName         nom du marchand affiché au voyageur
 * @param expectedDeliveryDate date à laquelle le marchand livre l'achat chez le voyageur
 */
public record ShoppingDetailsRequest(
        @Size(max = 40) String merchantCode,
        @NotBlank @Size(max = 80) String merchantName,
        @NotNull LocalDate expectedDeliveryDate
) {
}
