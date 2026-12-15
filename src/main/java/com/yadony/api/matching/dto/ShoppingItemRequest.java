package com.yadony.api.matching.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

/**
 * Article de la sélection joint à une demande d'achat en ligne ({@code ShoppingDetailsRequest#items}). Les règles de fond
 * sont contrôlées par {@code ShoppingGate#validateCreation}, avant toute écriture (422) : nom non vide une fois les
 * espaces regroupés ({@code shopping-invalid-item}), prix dans ]0 ; 100 000] toujours avec sa devise {@code [A-Z]{3}} ou
 * ni l'un ni l'autre ({@code shopping-invalid-item}), quantité de 1 à 99 et précisions de 120 caractères au plus une fois
 * nettoyées ({@code shopping-invalid-item}), lien {@code https} sans identifiants ni fragment
 * ({@code shopping-invalid-item-url}), image sous {@code bids/{senderId}/} ({@code invalid-photo-key}).
 *
 * <p>Quantité et précisions (lot 2c) n'ont pas d'annotation de validation : leur refus est une règle métier (422
 * {@code shopping-invalid-item}), pas une erreur de forme du corps. Absentes (build #952 et avant), elles valent une
 * quantité de 1 et aucune précision.
 *
 * @param name          nom de l'article lu sur sa page (ou saisi), 200 caractères au plus
 * @param priceAmount   prix affiché par le marchand, facultatif
 * @param priceCurrency devise du prix (code ISO à trois lettres), avec le prix seulement
 * @param productUrl    lien de la page de l'article chez le marchand, en HTTPS
 * @param imageKey      clé de la photo de l'article, téléversée par {@code POST /bids/photos}, facultative
 * @param quantity      nombre d'exemplaires voulus, de 1 à 99 ; absent = 1
 * @param options       taille, couleur ou détail voulus, 120 caractères au plus ; absent ou vide = aucune précision
 * @param merchantCode  code de la boutique de la vitrine d'où vient l'article (lot 3), facultatif ; un code hors vitrine
 *                      (« Autre site ») est accepté et enregistré nul
 */
public record ShoppingItemRequest(
        @NotBlank @Size(max = 200) String name,
        BigDecimal priceAmount,
        @Size(max = 3) String priceCurrency,
        @NotBlank @Size(max = 500) String productUrl,
        @Size(max = 300) String imageKey,
        Integer quantity,
        String options,
        @Size(max = 40) String merchantCode
) {

    /** Arité d'avant la quantité, les précisions (lot 2c) et la boutique (lot 3) : quantité 1, rien d'autre. */
    public ShoppingItemRequest(String name, BigDecimal priceAmount, String priceCurrency, String productUrl,
                               String imageKey) {
        this(name, priceAmount, priceCurrency, productUrl, imageKey, null, null, null);
    }

    /** Arité du lot 2c (quantité et précisions), sans boutique. */
    public ShoppingItemRequest(String name, BigDecimal priceAmount, String priceCurrency, String productUrl,
                               String imageKey, Integer quantity, String options) {
        this(name, priceAmount, priceCurrency, productUrl, imageKey, quantity, options, null);
    }

    /** Arité du lot 3 (boutique), sans quantité ni précisions. */
    public ShoppingItemRequest(String name, BigDecimal priceAmount, String priceCurrency, String productUrl,
                               String imageKey, String merchantCode) {
        this(name, priceAmount, priceCurrency, productUrl, imageKey, null, null, merchantCode);
    }

    /** Ni nom, ni lien, ni précisions : ils ne doivent jamais finir dans un journal. */
    @Override
    public String toString() {
        return "ShoppingItemRequest[priced=" + (priceAmount != null) + ", image=" + (imageKey != null)
                + ", quantity=" + quantity + "]";
    }
}
