package com.yadony.api.matching.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

/**
 * Article de la sélection joint à une demande d'achat en ligne ({@code ShoppingDetailsRequest#items}). Les règles de fond
 * sont contrôlées par {@code ShoppingGate#validateCreation}, avant toute écriture (422) : nom non vide une fois les
 * espaces regroupés ({@code shopping-invalid-item}), prix dans ]0 ; 100 000] toujours avec sa devise {@code [A-Z]{3}} ou
 * ni l'un ni l'autre ({@code shopping-invalid-item}), lien {@code https} sans identifiants ni fragment
 * ({@code shopping-invalid-item-url}), image sous {@code bids/{senderId}/} ({@code invalid-photo-key}).
 *
 * @param name          nom de l'article lu sur sa page (ou saisi), 200 caractères au plus
 * @param priceAmount   prix affiché par le marchand, facultatif
 * @param priceCurrency devise du prix (code ISO à trois lettres), avec le prix seulement
 * @param productUrl    lien de la page de l'article chez le marchand, en HTTPS
 * @param imageKey      clé de la photo de l'article, téléversée par {@code POST /bids/photos}, facultative
 * @param merchantCode  code de la boutique de la vitrine d'où vient l'article (lot 3), facultatif ; un code hors vitrine
 *                      (« Autre site ») est accepté et enregistré nul
 */
public record ShoppingItemRequest(
        @NotBlank @Size(max = 200) String name,
        BigDecimal priceAmount,
        @Size(max = 3) String priceCurrency,
        @NotBlank @Size(max = 500) String productUrl,
        @Size(max = 300) String imageKey,
        @Size(max = 40) String merchantCode
) {

    /** Arité d'avant {@code merchantCode} (lot 3) : boutique inconnue. */
    public ShoppingItemRequest(String name, BigDecimal priceAmount, String priceCurrency, String productUrl,
                               String imageKey) {
        this(name, priceAmount, priceCurrency, productUrl, imageKey, null);
    }

    /** Ni nom ni lien : ils ne doivent jamais finir dans un journal. */
    @Override
    public String toString() {
        return "ShoppingItemRequest[priced=" + (priceAmount != null) + ", image=" + (imageKey != null) + "]";
    }
}
