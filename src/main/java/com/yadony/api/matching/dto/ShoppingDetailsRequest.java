package com.yadony.api.matching.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;

/**
 * Bloc facultatif d'une création de colis : sa présence fait du colis un colis achat en ligne (shopping). Les règles
 * métier (avion, valeur, délai, preuve du panier) sont contrôlées par {@code ShoppingGate#validateCreation}, derrière
 * le drapeau {@code yadony.shopping.enabled}. Le transport se paie comme pour tout colis : le bloc ne change rien au
 * moyen de paiement.
 *
 * <p>Le panier part avec la demande, pour que le voyageur voie ce qu'il recevra avant d'accepter : au moins l'un de
 * {@code cartUrl} et {@code cartCaptureKey} (422 {@code shopping-cart-proof-required} sinon).
 *
 * @param merchantCode         code du marchand dans le catalogue, facultatif (saisie libre sinon)
 * @param merchantName         nom du marchand affiché au voyageur
 * @param expectedDeliveryDate date à laquelle le marchand livre l'achat chez le voyageur
 * @param cartUrl              lien du panier chez le marchand, en HTTPS (422 {@code shopping-invalid-cart-url} sinon)
 * @param cartCaptureKey       clé de la capture du panier, téléversée par {@code POST /bids/photos} : sous
 *                             {@code bids/{senderId}/} (422 {@code invalid-photo-key} sinon)
 */
public record ShoppingDetailsRequest(
        @Size(max = 40) String merchantCode,
        @NotBlank @Size(max = 80) String merchantName,
        @NotNull LocalDate expectedDeliveryDate,
        @Size(max = 500) String cartUrl,
        @Size(max = 300) String cartCaptureKey
) {
}
