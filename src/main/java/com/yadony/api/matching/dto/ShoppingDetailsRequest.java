package com.yadony.api.matching.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.LocalDate;
import java.util.List;

/**
 * Bloc facultatif d'une création de colis : sa présence fait du colis un colis achat en ligne (shopping). Les règles
 * métier (avion, valeur, délai, preuve du panier) sont contrôlées par {@code ShoppingGate#validateCreation}, derrière
 * le drapeau {@code yadony.shopping.enabled}. Le transport se paie comme pour tout colis : le bloc ne change rien au
 * moyen de paiement.
 *
 * <p>Le voyageur voit ce qu'il recevra avant d'accepter : au moins un article de la sélection ({@code items}) ou une
 * capture du panier ({@code cartCaptureKey}), 422 {@code shopping-cart-proof-required} sinon. Le lien du panier
 * ({@code cartUrl}) mène le plus souvent à l'accueil du marchand (un panier est lié à la session de l'expéditeur) : il
 * reste accepté et contrôlé s'il est fourni, mais ne suffit plus seul (lot 2b). Un corps sans {@code items} (builds
 * jusqu'au 1186 : capture obligatoire, lien facultatif) reste valable.
 *
 * @param merchantCode         code du marchand dans le catalogue, facultatif (saisie libre sinon)
 * @param merchantName         nom du marchand affiché au voyageur
 * @param expectedDeliveryDate date à laquelle le marchand livre l'achat chez le voyageur
 * @param cartUrl              lien du panier chez le marchand, en HTTPS (422 {@code shopping-invalid-cart-url} sinon)
 * @param cartCaptureKey       clé de la capture du panier, téléversée par {@code POST /bids/photos} : sous
 *                             {@code bids/{senderId}/} (422 {@code invalid-photo-key} sinon)
 * @param items                articles de la sélection, 20 au plus (422 {@code shopping-too-many-items} : le compte est
 *                             une règle métier, pas une contrainte du corps), absents ou vides pour les anciens builds
 * @param purchaser            qui passe la commande chez le marchand (lot 3) : absent ou {@code SENDER} (l'expéditeur,
 *                             seul mode construit) ; toute autre valeur, {@code TRAVELER} compris, répond 422
 *                             {@code shopping-purchaser-not-supported}
 */
public record ShoppingDetailsRequest(
        @Size(max = 40) String merchantCode,
        @NotBlank @Size(max = 80) String merchantName,
        @NotNull LocalDate expectedDeliveryDate,
        @Size(max = 500) String cartUrl,
        @Size(max = 300) String cartCaptureKey,
        @Valid List<ShoppingItemRequest> items,
        @Size(max = 16) String purchaser
) {

    /** Arité d'avant les articles de la sélection (lot 2b) : aucun article. */
    public ShoppingDetailsRequest(String merchantCode, String merchantName, LocalDate expectedDeliveryDate,
                                  String cartUrl, String cartCaptureKey) {
        this(merchantCode, merchantName, expectedDeliveryDate, cartUrl, cartCaptureKey, null, null);
    }

    /** Arité d'avant {@code purchaser} (lot 3) : l'expéditeur commande. */
    public ShoppingDetailsRequest(String merchantCode, String merchantName, LocalDate expectedDeliveryDate,
                                  String cartUrl, String cartCaptureKey, List<ShoppingItemRequest> items) {
        this(merchantCode, merchantName, expectedDeliveryDate, cartUrl, cartCaptureKey, items, null);
    }
}
