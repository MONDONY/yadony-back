# Shopping lot 3 : voyageurs filtrés et discussion d'une commande en ligne (Backend)

**Date:** 2026-12-15
**Status:** ✅ Complète (back ; la PR app jumelle vient après). Drapeau `YADONY_SHOPPING_ENABLED` éteint en production : rien n'est visible tant qu'on ne l'allume pas.

## Résumé
Termine le mode 1 du Shopping (l'expéditeur paie lui-même le marchand, le marchand livre chez le voyageur). Ce lot ajoute : des délais de boutique en fourchette (et Temu, AliExpress), la recherche des trajets compatibles avec la date de livraison, la négociation d'une commande sur tout trajet en avion (tours illimités, 7 jours d'inactivité), la discussion libre (messages, vocaux, appels) pendant la négociation, le paiement du transport seulement après l'accord, et le champ `purchaser` qui prépare le mode 2 (non construit).

## Décisions du propriétaire (priment sur le plan et la spec)
- « Autre site » (hors catalogue) : 10 à 25 jours, donc « livraison lente », date figée à aujourd'hui + 25 jours (l'ancien 7-14 est abandonné).
- Temu 10-25 et AliExpress 15-35 : « livraison lente », date figée à la fin de fourchette. Autres : Amazon 2-5, Zalando 2-5, Zara 3-7, H&M 3-7, ASOS 4-8, Shein 7-14. Marge avant départ : 2 jours.
- Une seule boutique par proposition (un bid shopping a un seul marchand) ; une sélection multi-boutiques se propose boutique par boutique.
- Tous les trajets en avion (négociable ou non), tours illimités, fil fermé après 7 jours sans nouvelle proposition de prix (les messages de la conversation ne comptent pas : `findStaleNegotiations` ne lit que les propositions du fil ; les faire compter serait une décision produit), garde-fou de 20 contre-offres par heure et par auteur (l'accord n'est pas limité).
- Espèces refusées pour un achat en ligne. Paiement du transport après l'accord. Achat en ligne retiré du formulaire classique (côté app).
- Vocaux, photos et appels ouverts pendant la négociation shopping ; le numéro de téléphone reste caché jusqu'à l'acceptation.

## Ordre de déploiement (OBLIGATOIRE)
1. PR #847 (migration V436) fusionnée ET déployée sur l'environnement visé AVANT ce lot (V437) : sinon Flyway refuse le démarrage (version inférieure non appliquée, pas d'out-of-order).
2. Ce lot back.
3. La PR app jumelle (cite cette PR, se fusionne après).
Compatibilité build 1188 et antérieurs (staging) : voir plus bas.

## Fichiers créés
- `shopping/ShoppingDeliveryWindows.java` : calcul statique de la fenêtre (plancher, fin, lente) et contrôle d'une date.
- `matching/dto/ShoppingDeliveryWindow.java` : résultat (min, max, slow, deliveryCountry, slowestMerchantCode).
- `matching/ShoppingTripSearch.java` : recherche `GET /announcements/shopping-trips`.
- `matching/dto/ShoppingTripsResponse.java` : réponse de cette recherche.
- `db/migration/V437__shopping_purchaser_item_merchant.sql` : colonnes `shopping_parcels.purchaser` et `shopping_parcel_items.merchant_code`.
- Tests : `ShoppingDeliveryWindowsTest`, `ShoppingTripSearchIT`, `AnnouncementSpecificationCountryTest`, `BidNegotiationShoppingIT`, `ShoppingParcelPurchaserSchemaIT`, `ShoppingNegotiationChatIT`, et les tests de fiches.

## Fichiers modifiés
- `shopping/merchants.yml`, `ShoppingMerchantCatalog`, `dto/ShoppingMerchantResponse` : fourchettes `deliveryDaysMin`/`deliveryDaysMax`, `deliveryCountry`, `slowDelivery`.
- `shopping/ShoppingProperties`, `application.yml` : `unknown-merchant-days-min/max` (10/25), `classic-path-enabled` (`YADONY_SHOPPING_CLASSIC_PATH_ENABLED`, vrai par défaut).
- `matching/ShoppingGate`, `shopping/ShoppingGateAdapter` : `deliveryWindow`, `checkDeliveryDate`, `requireEnabled`, `minDaysBeforeDeparture`, `classicPathEnabled` ; `validateCreation` refuse les espèces, le `purchaser` non pris en charge, applique plancher et date figée.
- `matching/BidNegotiationService`, `MatchingNegotiationConfig`, `BidRepository.findStaleNegotiations`, `BidNegotiationExpiryScheduler` : négociation shopping sur tout trajet avion, tours illimités, 168 h d'inactivité, 20 contre-offres par heure.
- `matching/BidService`, `BidCheckoutService` : bloc `shopping` refusé quand `classic-path-enabled` est faux.
- `matching/ContactWindow`, `messaging/ConversationMediaPolicy`, `messaging/ConversationService` (pré-filtre `isContactCandidate`), `calls/CallEligibilityService` : fenêtre de discussion élargie à une négociation shopping.
- `matching/AnnouncementController`, `AnnouncementService`, `AnnouncementSpecification`, `AnnouncementSearchExtras`, `AnnouncementSearchResponse` : trajets compatibles et filtres de pays.
- `ShoppingParcelEntity`, `ShoppingParcelItemEntity`, `ShoppingViewService`, DTO shopping : `purchaser`, `merchantCode`.
- `i18n/messages_{fr,en}.properties` : nouveaux messages d'erreur.
- Fiches assistant `kb/{fr,en}/achat-en-ligne.md`, `negocier-prix.md` (modifiées), `voyageurs-commande.md`, `discussion-commande.md` (nouvelles).

## Contrat d'API

### 1. `GET /api/v1/announcements/shopping-trips` (authentifié, tout rôle connecté ; invités exclus)
Paramètres : `merchantCodes` (répétable, 0 à 10 ; absent ou code inconnu = « Autre site »), `deliveryDate` (`YYYY-MM-DD`, facultatif ; défaut = fin de fourchette), `arrivalCountry` (ISO alpha-2, facultatif ; défaut = pays de résidence du lecteur, sauf s'il est le pays de départ (diaspora en France), puis `intentDestinationCountry` sous la même condition ; sinon pas de filtre d'arrivée. L'app passe `arrivalCountry` quand elle le connaît), `page` (≥ 0, défaut 0), `size` (1 à 50, défaut 20).

Réponse 200 :
```json
{
  "deliveryDate": "2027-01-09",
  "deliveryDateMin": "2026-12-25",
  "deliveryDateMax": "2027-01-09",
  "earliestDeparture": "2027-01-11",
  "slowDelivery": true,
  "trips": { "content": [ /* AnnouncementSearchResponse sans adresse de remise ni d'arrivée */ ], "page": 0, "size": 20, "totalElements": 0, "totalPages": 0 }
}
```
Règles : la boutique la plus lente fixe tout. `deliveryDateMin` = aujourd'hui (UTC) + plus grand minimum ; `deliveryDateMax` = aujourd'hui + plus grand maximum ; `earliestDeparture` = `deliveryDate` + 2 jours. `slowDelivery` = une fin de fourchette ≥ 15 jours (Temu, AliExpress, « Autre site »), et alors la date ne peut pas être avant `deliveryDateMax` (égale ou plus tardive : acceptée). Un jour de tolérance couvre le changement de jour UTC entre la vue et l'envoi (la veille du plancher ou de la date fixe passe). Les trajets listés : ACTIVE, avion, sans magasin de départ, pays de départ = pays de livraison de la boutique la plus lente (`FR`), pays d'arrivée = `arrivalCountry`, kilos restants > 0 (ou kilo libre), départ ≥ `earliestDeparture`, accepte carte ou mobile money, ni bloqué ni propre trajet du lecteur, sans demande vivante du lecteur dessus (sinon 409 `already-bid` à la création), sans commande en ligne accordée par le voyageur en attente de paiement carte (sinon 409 `shopping-agreement-pending`). Tri : départ croissant, puis prix au kilo.
Les trajets dont le voyageur n'accepte que les expéditeurs vérifiés (`acceptsUnverified` faux) ne sont PAS filtrés : l'app montre la porte de vérification d'identité avant l'envoi.

Erreurs (RFC 7807, `application/problem+json`) :
- 404 `feature-disabled` : drapeau éteint (contrôlé avant tout).
- 401 `unauthorized` : lecteur introuvable.
- 422 `invalid-request` : plus de 10 `merchantCodes`.
- 422 `shopping-delivery-too-early` : date sous le plancher (propriété `earliestDeliveryDate`).
- 422 `shopping-delivery-fixed` : date antérieure à la fin (moins un jour de tolérance) avec une boutique lente (propriété `deliveryDate`). L'app la traite comme `too-early` : recharger la vue des trajets.
- 409 `shopping-agreement-pending` (création) : le voyageur a déjà accepté le prix d'une commande de cet expéditeur sur ce trajet, en attente du paiement carte ; l'accord n'est jamais effacé par une nouvelle proposition. Payer par `/bids/{id}/negotiation/checkout`. Une demande carte impayée sans accord reste remplacée comme avant.
- 422 `shopping-delivery-too-far` : date au-delà d'aujourd'hui + 365 jours.

### 2. `GET /api/v1/announcements` : filtres ajoutés
`departureCountry`, `arrivalCountry` (ISO alpha-2, stricts, casse ignorée, vides ignorés). Les clients existants ne les envoient pas : aucun changement pour eux.

### 3. `GET /api/v1/config/shopping-merchants` (vitrine)
Chaque boutique : `code`, `name`, `startUrl`, `categories`, `deliveryDaysMin`, `deliveryDaysMax`, `slowDelivery`, `deliveryCountry`, `order`, et `deliveryDays` (= `deliveryDaysMax`, gardé pour les builds jusqu'au lot 2c). Temu (ordre 7) et AliExpress (ordre 8) sont ajoutées. Dans `merchants.yml`, la clé `deliveryDays` est refusée au démarrage.

### 4. Bloc `shopping` des trois créations
S'applique à `POST /api/v1/announcements/{id}/bids/negotiation` (chemin du lot), et au formulaire classique `POST /api/v1/announcements/{id}/bids` et `POST /api/v1/bids/checkout` (builds de recette ≤ 1188).
```json
"shopping": {
  "merchantCode": "zara", "merchantName": "Zara", "expectedDeliveryDate": "2027-01-04",
  "cartUrl": null, "cartCaptureKey": null,
  "purchaser": "SENDER",
  "items": [ { "name": "...", "price": 29.9, "quantity": 1, "merchantCode": "zara" } ]
}
```
Champs ajoutés : `shopping.purchaser` (facultatif, 16 caractères au plus) et `shopping.items[].merchantCode` (facultatif, 40 au plus ; nul pour une saisie libre).
- `purchaser` : absent ou `SENDER` accepté ; `TRAVELER` ou toute autre valeur : 422 `shopping-purchaser-not-supported` (mode 2 non construit).
- Espèces : 422 `shopping-cash-not-allowed` sur les trois chemins.
- Date : 422 `shopping-delivery-too-early` / `shopping-delivery-fixed` comme ci-dessus ; `shopping-delivery-in-past` et `shopping-delivery-too-late` (départ − 2 jours) existent déjà.
- Chemin classique fermé (`classic-path-enabled` faux) : 404 `feature-disabled` si le drapeau Shopping est éteint, sinon 422 `shopping-classic-path-closed`.
- `ShoppingView` (lecture de la fiche) sert `purchaser` ; chaque article sert `merchantCode`.

### 5. Négociation : `BidNegotiationResponse`
Champs ajoutés en fin : `roundsLimited` (booléen ; `false` pour un fil shopping, `true` sinon) et `shoppingPurchaser` (`SENDER`, nul hors shopping). Pour un fil shopping : `canCounter` = c'est mon tour, `maxRounds = max(config, round + 1)` (la jauge des anciens builds reste cohérente), `expiresAt` = dernier message + 168 h (72 h pour un colis ordinaire).
- `propose` n'exige plus un trajet négociable quand le bloc `shopping` est présent (sinon 422 `announcement-not-negotiable`) ; il exige un trajet en avion (`shopping-air-only`).
- 429 `negotiation-rate-limited` : au-delà de 20 contre-offres par heure par auteur sur un fil shopping. L'accord, le refus et le retrait ne comptent pas.
- Le paiement n'a lieu qu'à l'accord : carte, statut `AWAITING_PAYMENT` puis `POST /bids/{id}/negotiation/checkout` ; mobile money, statut `PENDING` puis acceptation. L'app n'appelle jamais `/bids/checkout` pour ce parcours.

### 6. Discussion
Pendant `NEGOTIATING` d'un bid `SHOPPING`, la conversation expéditeur-voyageur (`GET /conversations/bid/{bidId}`) autorise photos, vocaux et appels (`mediaAllowed`, `callAvailable` vrais dans la liste et le détail). La conversation du destinataire n'est pas touchée. `phoneVisible`, `GET /bids/{id}/contact` (403) et le bouton téléphone restent inchangés : le numéro reste caché jusqu'au paiement (`ACCEPTED`), même après l'accord sur le prix. Le texte libre passe par Firestore (règles hors dépôt : à vérifier à l'essai). Après l'accord (`PENDING` mobile money, `AWAITING_PAYMENT` carte, avec un prix d'accord posé), photos, vocaux et appels restent ouverts jusqu'à `ACCEPTED` (`ContactWindow.isChatOpen`) ; une négociation refusée ou expirée les referme.

## EXIGENCES pour l'app (contrat)
- Toujours envoyer `purchaser: "SENDER"` dans le bloc `shopping`, sur les trois chemins de création : jamais nul, jamais omis. C'est le marqueur « build du lot 3 » : sans lui (et sans `merchantCode` d'article), le back applique l'ancien comportement (articles sans code ignorés dans la fenêtre).
- Pour `GET /announcements/shopping-trips`, envoyer le code `other` (code inconnu) pour chaque article de saisie libre : la prévisualisation compte alors « Autre site » (10-25 jours, date figée) comme la création, sinon l'app montre des trajets que la création refuse.
- Une proposition = une boutique : ne jamais mélanger des codes de boutiques dans un même `POST`.
- Ne jamais envoyer de date de départ minimale : le back la recalcule.
- Tolérer l'ancien back : `shopping-trips` en 404 sans `feature-disabled`, `roundsLimited` absent (jauge habituelle), `shoppingPurchaser` absent (`SENDER`), catalogue sans fourchette (`deliveryDays` comme min et max).

## Compatibilité builds ≤ 1188 (lot 2c) et ancien contrat
- `deliveryDays` reste servi (= fin de fourchette).
- Un corps sans `purchaser` et sans `merchantCode` d'article est traité comme un ancien build : la fenêtre ne compte que le `merchantCode` du bloc (pas de date figée à J+25 sur un article sans code).
- Conséquence acceptée (staging, drapeau éteint en prod) : un build ≤ 1188 peut recevoir un 422 `shopping-delivery-too-early` (plancher de date), ou `shopping-cash-not-allowed` pour des espèces, sur le formulaire classique.
- Recommandation : passer `YADONY_SHOPPING_CLASSIC_PATH_ENABLED=false` dès qu'aucun build de recette ≤ 1188 n'est utilisé, puis retirer le chemin classique au lot suivant.
- **Obligatoire avant d'allumer le shopping en prod : passer `YADONY_SHOPPING_CLASSIC_PATH_ENABLED=false`.** Tant qu'il vaut `true` (défaut, nécessaire à l'app de staging avant la sortie du lot 3 app), `/bids/checkout` avec un bloc shopping débite l'expéditeur avant tout accord du voyageur.
- Les demandes d'achat en espèces déjà en base restent valides (gardes inchangées) ; seules les créations sont refusées.

## Migration V437
Additive : `shopping_parcels.purchaser VARCHAR(16) NOT NULL DEFAULT 'SENDER'` avec CHECK `SENDER|TRAVELER` ; `shopping_parcel_items.merchant_code VARCHAR(40)` nullable. Les fiches existantes valent `SENDER`. Dépend de V436 (#847) : voir l'ordre de déploiement.

## Configuration
- `YADONY_SHOPPING_CLASSIC_PATH_ENABLED` (vrai par défaut ; à passer à `false` avant d'allumer le shopping en prod), `yadony.shopping.unknown-merchant-days-min/max` (10/25).
- `YADONY_MATCHING_NEGOTIATION_SHOPPING_INACTIVITY_HOURS` (168), `YADONY_MATCHING_NEGOTIATION_SHOPPING_MAX_MESSAGES_PER_HOUR` (20).

## Mode 2 (non construit, préparé)
Le voyageur achète lui-même. S'insérera ainsi : `purchaser: TRAVELER` accepté derrière un drapeau `yadony.shopping.traveler-purchase-enabled` ; à l'accord, l'expéditeur verse le prix des articles et le transport ; caution mobile money du voyageur (rail pawaPay existant) ou séquestre de l'expéditeur sur le prix des articles ; preuve d'achat (capture de la commande marchand, nouvelle étape `PURCHASE_PROOF` dans la fiche shopping, pas dans `BidStatus`) ; taux de change figé à l'accord pour rembourser le voyageur dans sa devise. Ce lot ne crée que la colonne, le contrat et le refus 422. Aucun statut, étape ni texte ne code « l'expéditeur achète » en dur : l'app lit `purchaser`.

## Fiches assistant
`voyageurs-commande` (route `/shopping`) et `discussion-commande` (routes `/shopping`, `/messages`) créées en FR et EN, `achat-en-ligne` et `negocier-prix` mises à jour. Les routes sont déjà dans la liste blanche. Routes de l'app prévues par le plan B (non utilisées par les fiches : elles exigent un `extra`) : `/shopping/voyageurs` (`kShoppingTripsRoute`) et `/shopping/proposer` (`kShoppingProposalRoute`) ; l'app doit les créer à l'identique, et toute fiche qui les citerait doit les ajouter à la liste blanche.
À aligner après la fusion de #847 : la fiche `selection-shopping` (lot 2c, « part avec toute votre sélection ») arrive par #847 ; elle doit passer à « une boutique par proposition » et pointer vers `voyageurs-commande`.

## Pièges et points d'attention
- Ordre des contrôles de date : `fixed` avant `too-early` ; pour une boutique lente sous le plancher, c'est `fixed` qui répond. Les deux tolèrent un jour (`ShoppingDeliveryWindows.DAY_CHANGE_GRACE_DAYS`).
- Accord et contre-offre verrouillent le fil (`BidRepository.lockForUpdate`, avant la lecture) : un double envoi n'écrit pas deux messages ; le garde-fou de 20/h ne peut pas être dépassé par course.
- `LIVE_BID_STATUSES` de `ShoppingTripSearch` doit suivre la garde `already-bid` de `BidService.assertCanBidOn` (le statut `AWAITING_PAYMENT` mobile money n'y figure pas : 409 possible, rare).
- Un trajet de société (porteur `carrierId`) dont le lecteur est le porteur n'est pas exclu de la liste ; les règles de création le refusent.
- `phoneVisible` et `contactWindowOpen` ne doivent jamais lire `isChatOpen` : le numéro doit rester caché pendant la négociation.

## Critères d'acceptation couverts
- [x] Les trajets proposés partent au moins 2 jours après la date de livraison, en avion, du pays de la boutique la plus lente : `ShoppingTripSearchIT`.
- [x] Temu, AliExpress et « Autre site » : date figée ; plancher respecté : `ShoppingDeliveryWindowsTest`, `ShoppingGateAdapterValidationTest`.
- [x] Une proposition de commande ne débite rien et se négocie sans limite de tours, 7 jours sans nouvelle proposition : `BidNegotiationShoppingIT`, `BidNegotiationExpirySchedulerTest`, `BidNegotiationRepositoryTest`.
- [x] Messages, vocaux et appels pendant la négociation, numéro caché : `ShoppingNegotiationChatIT`, `ContactWindowTest`, `ConversationMediaPolicyTest`, `CallEligibilityServiceTest`.
- [x] Espèces refusées, `purchaser` refusé hors `SENDER` : `ShoppingBidCreationIT`, `ShoppingGateAdapterValidationTest`.
- [x] Fiches assistant FR et EN à jour, corps ≤ 2 000 caractères, routes dans la liste blanche : `KnowledgeBaseFichesTest`.

## Tests
- Chaque tâche du lot a lancé ses classes par nom exact, vertes ; la suite complète et la couverture JaCoCo (≥ 90 %) sont rejouées par la CI de la PR.
- Fiches : `KnowledgeBaseFichesTest` (69), `KnowledgeBaseLoaderTest`, `KnowledgeBaseSearchTest`, `KnowledgeBaseBrouillonPublicationTest` : 136 tests verts.

## Décisions techniques
- Calcul des dates dans `shopping/` derrière le port `ShoppingGate` : `matching/` ne lit pas le catalogue (événements et ports uniquement entre packages).
- Pré-filtre `isContactCandidate` modifié plutôt qu'une projection : la liste des conversations charge déjà le `BidEntity`.
- Cartes de `shopping-trips` sans aucune adresse (plus strict que la recherche publique).
- Fil unifié (négociation + chat) écarté : deux sources (API et Firestore) à fusionner, risque de régression du chat ; l'app relie les deux écrans.
