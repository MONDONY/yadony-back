# Story : Shopping lot 2b, articles de la sélection, partie back

Suite des lots 1 et 2 (`story-shopping-lot1-back.md`, `story-shopping-lot2-merchants.md`). Spec :
`docs-claude/docs/superpowers/specs/2026-12-14-shopping-selection-discussion-design.md` (D1, D2, C2, C3). Le lien du
panier menait à l'accueil du marchand (un panier est lié à la session de l'expéditeur) : la demande porte désormais les
articles choisis (« Ajouter à ma sélection » dans l'app), que le voyageur voit avant d'accepter. Drapeau inchangé :
`yadony.shopping.enabled` (`YADONY_SHOPPING_ENABLED`) ne ferme que la création.

## Contrat JSON

Requête, trois routes (`POST /bids/checkout`, `POST /announcements/{id}/bids`, `POST /announcements/{id}/bids/negotiation`) :

```json
"shopping": {"merchantCode": "zara", "merchantName": "Zara", "expectedDeliveryDate": "2026-12-20",
  "cartCaptureKey": null, "cartUrl": null,
  "items": [{"name": "Robe midi satinée", "priceAmount": 39.95, "priceCurrency": "EUR",
             "productUrl": "https://www.zara.com/fr/fr/robe-midi-p02731.html",
             "imageKey": "bids/<senderId>/<uuid>.jpg"}]}
```

- `items` facultatif (absent, `null` ou `[]` = aucun article). `priceAmount`, `priceCurrency` et `imageKey` facultatifs.
- `ShoppingItemRequest(name, priceAmount, priceCurrency, productUrl, imageKey)` dans `matching/dto/` ;
  `ShoppingDetailsRequest` gagne `items` en dernier composant, et garde un constructeur à 5 arguments (`items = null`).
- L'image est téléversée par `POST /bids/photos` (clé sous `bids/{senderId}/`). Le back ne reçoit jamais l'URL d'image
  du marchand.

Réponse :

- `BidResponse.shopping.items` : `[{"id", "position", "name", "priceAmount", "priceCurrency", "productUrl", "imageUrl"}]`,
  dans l'ordre de la sélection. `imageUrl` = URL signée 1 h, absente sans photo ou une fois purgée. Servi aux deux
  parties à tout statut, dans les listes comme au détail (aucune donnée personnelle) ; `[]` pour tout autre lecteur.
- `BidNegotiationResponse.shoppingItems` (dernier champ) : la même liste, aux deux parties du fil ; `[]` pour un colis
  ordinaire.

## Règles (422, `validateCreation`, avant toute écriture, dans cet ordre)

1. `shopping-too-many-items` : plus de 20 articles (le compte est une règle métier, pas un `@Size` du corps).
2. Pour chaque article : `shopping-invalid-item` (élément nul ; nom vide une fois retirés les caractères de format
   invisibles (`Character.FORMAT` : largeur nulle, sens d'écriture, U+FEFF) et regroupés les blancs, plus de 200
   caractères ou porteur d'un caractère de contrôle ; prix hors de ]0 ; 100 000], échelle hors de [-10 ; 10] ou plus de
   deux décimales significatives, contrôlés dans cet ordre et en coût borné AVANT toute mise à l'échelle, 39,950
   accepté, 39,955 refusé, jamais arrondi ; prix sans devise ou l'inverse ; devise hors `[A-Z]{3}` ou inconnue de
   l'ISO 4217 (`ZZZ`), minuscules refusées) ; `shopping-invalid-item-url` (`ShoppingInputs.publicHttpsUrl` : règles
   de `httpsUrlOrNull`, plus aucun `@` dans l'autorité, aucun `#`, vide refusé) ; `invalid-photo-key` (image hors
   `bids/{senderId}/`).
3. `shopping-invalid-cart-url` si un lien du panier est fourni et invalide ; `invalid-photo-key` pour une capture d'un
   autre.
4. `shopping-cart-proof-required` : ni article ni capture. Un lien du panier seul ne suffit plus.

`recordCreation` : `invalid-photo-key` si une image (photo d'article ou capture du panier) est déjà portée par un
article vivant ou une capture vivante d'une AUTRE offre vivante, avant toute écriture. Nom nettoyé, prix à l'échelle
des centimes (exact), lien et clé rognés en base. Deux remparts contre un prix démesuré : la lecture du corps
(`JacksonConfig.BoundedBigDecimalDeserializer`, existant : échelle au plus 18, 15 chiffres entiers) répond 400
`malformed-request` à `1E-300000000` ; dans ces bornes, le port refuse en 422 `shopping-invalid-item`
(`ShoppingItemsCreationIT.extremePriceExponentsAreRefusedQuickly`). Le port reste borné aussi hors HTTP.

## Compatibilité build 1186

Le build 1186 envoie capture obligatoire + lien facultatif, sans `items` : accepté tel quel (lien enregistré, liste
d'articles vide en réponse). Verrouillé par `ShoppingGateAdapterItemsTest.legacyCaptureAndLinkStillAccepted` et
`ShoppingItemsCreationIT.legacyBodyWithoutItemsIsStillAccepted`. Un ancien client ignore `items` et `shoppingItems`.

## Base (V435)

Table `shopping_parcel_items` : `bid_id` (FK `bids`), `position` 0 à 19, `name` ≤ 200,
`price_amount` NUMERIC(12, 2) > 0, `price_currency`, les deux ou aucun (CHECK), `product_url` ≤ 500, `image_key` ≤ 300,
`image_purged_at`, colonnes de `BaseEntity`. Index partiels : articles vivants par offre, lignes à image non purgée. Entité
`ShoppingParcelItemEntity` (`@Where deleted_at IS NULL`, `toString` sans nom ni lien), dépôt
`ShoppingParcelItemRepository`.

Reprise d'un paiement en attente : les articles vivants sont supprimés en douceur ET détachés (`image_key = NULL`), les
nouveaux insérés aux positions 0..n-1 ; reprise en colis ordinaire (`details == null`) : même retrait. Aucun index unique
sur la position : l'ordre de flush d'Hibernate (insertions avant mises à jour) ne peut pas heurter les anciennes lignes.

## Rétention

- `ShoppingPhotoReferenceSource` revendique les images d'articles non purgées sous `bids/` (lignes supprimées comprises).
- `ShoppingPhotoPurgeParticipant` : candidats = photos des fiches ∪ captures de commande ∪ `findBidIdsWithLiveImages()`.
  Nouveau groupe « images d'articles » par offre, même échéance que la capture du panier (`Due.ALL` et `Due.CART_ONLY`,
  offre supprimée en douceur + N jours), marqueur `image_purged_at` posé sur toutes les lignes du groupe seulement si
  tous ses objets sont partis. Un objet encore porté par une autre demande non purgée (photo d'article ou capture du
  panier) est gardé, clé par clé ; la capture du panier regarde aussi les articles des autres demandes. Audit
  `SHOPPING_PHOTOS_PURGED` : `count` et `reason` seulement.

## Messages et assistant

- `problem.shopping-too-many-items.*` (« 20 articles au plus par demande »), `problem.shopping-invalid-item.*`,
  `problem.shopping-invalid-item-url.*` ; `problem.shopping-cart-proof-required.detail` : « Ajoutez au moins un article
  de votre sélection, ou une capture de votre panier… » (FR et EN).
- Fiche `achat-en-ligne` (FR et EN, même `id`, routes inchangées) : boutique, « Ajouter à ma sélection » sur la page de
  chaque article, puis recherche d'un voyageur ; photo, nom, prix et lien vus par le voyageur, capture du panier à
  défaut ; rien d'acheté avant son accord, puis commande chez le marchand livrée à son adresse ; transport payé « par carte ou
  Mobile Money, selon ce que le trajet accepte » (plus d'espèces : l'app les masque pour un achat en ligne) ; mots-clés
  « sélection, article ».

## Tests

`ShoppingGateAdapterItemsTest`, `ShoppingViewServiceItemsTest`, `ShoppingPhotoPurgeParticipantItemsTest`,
`ShoppingItemsCreationIT` (trois routes, lecture par les parties, tiers refusé, fil de négociation, build 1186, refus),
`ShoppingParcelItemsSchemaIT` (V435 sur Postgres), `ShoppingPhotoReferenceSourceTest` (images d'articles),
`KnowledgeBaseFichesTest`. Tests existants adaptés à la règle D2 : `ShoppingBidFixtures.shopping(n)` joint un article,
`ShoppingBidCreationHttpIT` aussi, `ShoppingGateCreationTest` (lien seul refusé), reprise avec remplacement des articles
dans `ShoppingBidCreationIT`. Tests ciblés en local, suite complète et couverture par la CI.
