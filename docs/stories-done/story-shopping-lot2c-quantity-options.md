# Story : Shopping lot 2c, quantité et précisions de chaque article, partie back

Suite du lot 2b (`story-shopping-lot2b-items.md`). Spec :
`docs-claude/docs/superpowers/specs/2026-12-15-shopping-lot2c-ux-design.md` (D5, C11). Après l'essai du build 1188, rien
ne disait combien d'exemplaires ni quelle taille ou couleur l'expéditeur voulait : chaque article de la sélection porte
désormais une quantité et des précisions facultatives, que le voyageur voit avant d'accepter. Drapeau inchangé :
`yadony.shopping.enabled` (`YADONY_SHOPPING_ENABLED`) ne ferme que la création.

## Contrat JSON

Requête, trois routes (`POST /bids/checkout`, `POST /announcements/{id}/bids`, `POST /announcements/{id}/bids/negotiation`) :

```json
"items": [{"name": "Robe midi satinée", "priceAmount": 39.95, "priceCurrency": "EUR",
           "productUrl": "https://www.zara.com/fr/fr/robe-midi-p02731.html",
           "imageKey": "bids/<senderId>/<uuid>.jpg",
           "quantity": 2, "options": "M, bleu marine"}]
```

- `quantity` (entier) et `options` (texte) facultatifs, ajoutés en fin de `ShoppingItemRequest`. Absent ou `null` :
  quantité 1, aucune précision. Aucune annotation de validation sur ces deux champs : leur refus est une règle métier.
- `ShoppingItemRequest(name, priceAmount, priceCurrency, productUrl, imageKey, quantity, options)` garde un constructeur
  à 5 arguments (`quantity = null`, `options = null`).

Réponse :

- `BidResponse.shopping.items[]` et `BidNegotiationResponse.shoppingItems[]` gagnent `quantity` (toujours présent, 1 par
  défaut) et `options` (absent du JSON quand il est nul, `default-property-inclusion: NON_NULL`). Mêmes lecteurs que le
  lot 2b : les deux parties, à tout statut, dans les listes comme au détail ; `[]` pour un tiers.
- `ShoppingView.ItemView(id, position, name, priceAmount, priceCurrency, productUrl, imageUrl, quantity, options)` garde
  un constructeur à 7 arguments (`1, null`). `BidNegotiationResponse` n'a pas changé : il porte la même liste.

## Règles (422 `shopping-invalid-item`, `validateCreation`, avant toute écriture)

Pour chaque article, dans cet ordre : nom, prix et devise (lot 2b), puis **quantité**, puis **précisions**, puis lien
(`shopping-invalid-item-url`) et image (`invalid-photo-key`).

- Quantité : nulle = 1 ; hors de [1 ; 99] refusée (0, 100, -1, `Integer.MIN_VALUE`, `Integer.MAX_VALUE`).
- Précisions : nettoyées comme le nom (`ShoppingGateAdapter.visibleText`, extrait de `itemName` : caractères
  `Character.FORMAT` retirés, blancs Unicode regroupés en une espace, rogné) ; vides une fois nettoyées = `null` ; plus de
  120 caractères (comptés après nettoyage) ou caractère de contrôle ISO restant : refusées.
- Le message (`problem.shopping-invalid-item.detail`, FR et EN) cite les bornes : « Chaque article doit avoir un nom, une
  quantité de 1 à 99, des précisions de 120 caractères au plus, et un prix supérieur à zéro (100 000 au plus) avec sa
  devise, comme EUR, ou ni prix ni devise. » Il ne reprend jamais le texte reçu.

`recordCreation` écrit la quantité et les précisions contrôlées sur chaque nouvelle ligne ; une reprise remplace les
lignes (les anciennes sont retirées comme au lot 2b), les nouvelles portent leurs propres quantité et précisions.

## Compatibilité

- **Build #952 (app en circulation)** : n'envoie ni `quantity` ni `options`. Accepté sans erreur, comportement identique
  à avant (quantité 1, aucune précision ; seule différence en réponse : `quantity: 1` en plus, ignoré par l'app qui lit
  des clés nommées). Verrouillé par `ShoppingGateAdapterItemsTest.legacyItemWithoutQuantityGetsOne` et
  `ShoppingItemsCreationIT.legacyBodyWithoutQuantityServesOne`.
- **Ancien back et nouvelle app** : l'ancien back ignore `quantity` et `options` (`fail-on-unknown-properties: false`) :
  rien ne plante, mais quantité et précisions sont perdues en silence (le voyageur voit 1). D'où l'ordre : cette PR
  back fusionnée et déployée avant la PR app du lot 2c.

## Base (V436)

```sql
ALTER TABLE shopping_parcel_items ADD COLUMN quantity SMALLINT NOT NULL DEFAULT 1;
ALTER TABLE shopping_parcel_items ADD CONSTRAINT chk_shopping_items_quantity CHECK (quantity BETWEEN 1 AND 99);
ALTER TABLE shopping_parcel_items ADD COLUMN options VARCHAR(120);
```

Migration additive : les lignes existantes valent 1, sans précisions. Entité `ShoppingParcelItemEntity` :
`quantity` (`short`, valeur Java par défaut 1 : jamais de NULL inséré, H2 des tests compris) et `options` (120).
`toString` ne montre ni nom, ni lien, ni précisions.

## Vie privée

Ni le nom, ni les précisions, ni le lien d'un article ne vont dans un journal, un audit, un `toString` ou un message
d'erreur. `ShoppingItemRequest.toString` : `priced`, `image`, `quantity` seulement.

## Assistant

- Nouvelle fiche `selection-shopping` (FR et EN, même `id`, route `/shopping` « Shopping ») : ajout sur la page d'un
  article (photo, nom, prix, lien de la page ouverte avec la couleur choisie), ajout au titre de la page à défaut (prix
  et photo à compléter), quantité (1 à 99) et taille, couleur ou détail (120 caractères) après chaque ajout ou
  « Passer », « Déjà dans ma sélection » puis « Ajouter une autre taille » (une ligne par précision), prix « ≈ » dans la
  devise du lecteur (le marchand facture dans la sienne), « Continuer vos achats » sans perdre la sélection, une demande
  par boutique avec « Trouver un voyageur », panier du marchand payé seulement après l'accord.
- Fiche `achat-en-ligne` (FR et EN) : « Si vous ne pouvez pas ajouter vos articles, joignez une capture de votre panier »
  devient « Vous pouvez aussi joindre une capture de votre panier. » (l'ajout réussit toujours au lot 2c).
- Effet seulement après déploiement du back (fiches lues au démarrage depuis le jar).

## Tests

- `ShoppingGateAdapterItemsTest` : `storesQuantityAndOptions`, `legacyItemWithoutQuantityGetsOne`,
  `rejectsQuantityOutOfRange` (dont l'ordre : avant le lien), `rejectsOptionsOverHundredTwenty`,
  `blankOptionsStoredAsNull`, `rejectsOptionsWithControlCharacter`, `repriseReplacesQuantityAndOptions`,
  `toStringHidesOptions`.
- `ShoppingItemsCreationIT` (Postgres, HTTP) : `itemsServeQuantityAndOptionsToBothParties` (fiche et fil, expéditeur et
  voyageur), `legacyBodyWithoutQuantityServesOne`, `quantityOrOptionsOutOfBoundsAreRefused` (422, bornes dans le
  message, rien d'écrit).
- `ShoppingParcelItemsSchemaIT` (V436 sur Postgres) : `quantityOutsideOneToNinetyNineRefusedByDatabase`,
  `quantityDefaultsToOne`, `quantityAndOptionsRoundTripThroughTheEntity`.
- `ShoppingViewServiceItemsTest` : `itemViewCarriesQuantityAndOptions`, `sevenArgumentItemViewDefaultsToOneAndNoOptions`.
- `KnowledgeBaseFichesTest` : `selectionShopping_existeEnFrEtEn_memeIdEtRoute_avecLesBornesDuBack_sousLaLimite`,
  `lesQuestionsSurLaSelectionShoppingTrouventSaFiche`, fiche `achat-en-ligne` adaptée.
- `ShoppingBidFixtures.itemRows` (lecture des articles vivants avec quantité et précisions).

Tests ciblés en local (`ShoppingGateAdapterItems*`, `ShoppingItemsCreation*`, `ShoppingParcelItemsSchema*`,
`ShoppingViewServiceItems*`, `KnowledgeBase*`, puis `Shopping*` et `BidNegotiation*`) ; suite complète et couverture
par la CI.
