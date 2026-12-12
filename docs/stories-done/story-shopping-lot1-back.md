# Colis « achat en ligne » (shopping), lot 1 (Backend)

**Date:** 2026-12-12
**Status:** ✅ Complète côté back, derrière le drapeau `YADONY_SHOPPING_ENABLED` (éteint par défaut)
**Conception:** `docs-claude/docs/superpowers/specs/2026-12-12-shopping-colis-achat-en-ligne-design.md`
**PR jumelle:** app (créer, accord du voyageur, commandes, réception, report, carton orphelin), fusionnée APRÈS cette PR.

## Résumé
Un expéditeur commande chez un marchand étranger (Shein, Zara, Amazon…), le fait livrer chez un voyageur Yadony en France, et le voyageur le lui apporte. Yadony ne touche pas à l'argent de l'article : seul le transport passe par Yadony, **par carte seulement**, sur un **trajet en avion**.

Ce lot livre tout le parcours côté serveur, sans la vitrine de boutiques (lot 2) ni le rattachement d'un colis reporté à un autre trajet :
- création du colis (trois routes de création existantes, bloc `shopping`) ;
- accord de réception du voyageur (adresse, nom sur le colis, case cochée), exigé avant sa contre-offre ou son acceptation ;
- adresse, nom complet et téléphone du voyageur **visibles de l'expéditeur seulement après paiement** (colis accepté) ;
- commandes enregistrées par l'expéditeur (plusieurs possibles) ;
- réception par le voyageur (photos, poids réel, conforme ou problème) : conforme, elle remplace le scan QR du départ ;
- report au départ du trajet (ni expiré, ni annulé, ni marqué absent), rattrapage horaire, rappels J-2 et J-1, annulation sans frais d'un colis reporté, annulation automatique avec remboursement après 60 jours ;
- carton arrivé après l'annulation : déclaration du voyageur, push à l'expéditeur, alerte au support ;
- conservation et purge des photos de réception, des photos du carton orphelin et des captures de commande ;
- fiche de l'assistant FR et EN `achat-en-ligne`, avec renvoi depuis `remise-colis` et `annuler-envoi`.

## Ce que l'app doit implémenter
1. **Drapeau** : lire `GET /config/shopping-enabled` (`{"enabled": bool}`, public). Éteint, ne rien montrer ; les routes répondent 404 `feature-disabled`.
2. **Création** : à l'étape 2 du parcours en 4 écrans, choix « J'ai déjà le colis » / « Je l'achète en ligne ». Pour un achat en ligne, envoyer le bloc `shopping` `{merchantCode, merchantName, expectedDeliveryDate}` dans les trois requêtes de création existantes (`POST /bids/checkout`, `POST /announcements/{announcementId}/bids`, `POST /announcements/{announcementId}/bids/negotiation`) avec `parcelValue` obligatoire et paiement `STRIPE`. Griser l'option si le trajet n'est pas en avion ou n'accepte pas la carte. Date de livraison au moins 2 jours avant le départ (`yadony.shopping.min-days-before-departure`).
3. **Accord du voyageur** : feuille ouverte une seule fois, à son premier geste positif (contre-offre, accord, acceptation) : adresse de son carnet ou nouvelle adresse, nom sur le colis, case cochée → `PUT /bids/{bidId}/shopping/reception-consent`. Sans cet accord, la contre-offre ou l'acceptation répond 422 `shopping-reception-consent-required`. Modifiable tant que le colis n'est pas accepté (409 `shopping-consent-locked` ensuite).
4. **Fiche du colis** : lire `BidResponse.parcelKind` (`STANDARD` ou `SHOPPING`) et `BidResponse.shopping` (`ShoppingView`). `receptionAddress` n'arrive à l'expéditeur qu'une fois le colis accepté (`ACCEPTED` à `ARRIVED`) : carte « Livrer chez [prénom] » avec « Copier » et « Tout copier ». Le champ `phone` est nul si le voyageur a masqué son numéro.
5. **Commandes** : « J'ai passé commande » → `POST /bids/{bidId}/shopping/orders` ; corriger `PUT …/orders/{orderId}` ; retirer `DELETE …/orders/{orderId}`. La capture facultative est téléversée avant (clé sous `bids/{senderId}/`).
6. **Réception** (voyageur) : photos téléversées par `POST /storage/upload/tracking` (clés sous `tracking/{bidId}/`), puis `POST /bids/{bidId}/shopping/reception`. Poids réel supérieur au poids prévu : proposer le supplément existant. Colis reporté : la réception est enregistrée mais le colis n'est pas remis.
7. **Carton orphelin** (voyageur) : bouton « Je l'ai reçu » sur un colis annulé ou refusé → `POST /bids/{bidId}/shopping/stray-arrival` (photos facultatives).
8. **Absences** : ne jamais proposer « Signaler une absence » sur un colis `SHOPPING` (409 `shopping-noshow-not-applicable`). Pas de scan ni de déclaration de remise non plus : la remise passe par la réception (409 `shopping-handover-by-reception-only`).
9. **Discussion de prix** : les réponses `BidNegotiationResponse` portent `parcelKind`, `shoppingMerchantName`, `shoppingExpectedDeliveryDate` et `shoppingConsentGiven` (jamais l'adresse).
10. **Notifications** : nouveaux types `SHOPPING_FIRST_ORDER`, `SHOPPING_RECEIVED`, `SHOPPING_PROBLEM`, `SHOPPING_DEFERRED`, `SHOPPING_DEFERRED_TRAVELER`, `SHOPPING_REMINDER`, `SHOPPING_DEFERRAL_EXPIRED`, `SHOPPING_DEFERRAL_EXPIRED_TRAVELER`, `SHOPPING_STRAY_ARRIVAL`, tous avec renvoi vers la fiche du colis.

## Routes

| Route | Rôle | Corps | Réponse |
|-------|------|-------|---------|
| `GET /config/shopping-enabled` | public | | `{"enabled": bool}` |
| `POST /bids/checkout`, `POST /announcements/{announcementId}/bids`, `POST /announcements/{announcementId}/bids/negotiation` (les trois routes de création existantes) | expéditeur | bloc `shopping` `{merchantCode, merchantName, expectedDeliveryDate}` + `parcelValue` | comme aujourd'hui |
| `PUT /bids/{bidId}/shopping/reception-consent` | voyageur du trajet | `{pickupAddressId \| label, street, extra, postalCode, city, country, recipientName, consent: true}` | `{bidId, state, consentAt}` |
| `POST /bids/{bidId}/shopping/orders` | expéditeur | `{orderNumber, amount, currency, expectedDeliveryDate?, trackingUrl? (https), captureKey?}` | 201 `BidResponse` |
| `PUT /bids/{bidId}/shopping/orders/{orderId}` | expéditeur | idem | 200 `BidResponse` |
| `DELETE /bids/{bidId}/shopping/orders/{orderId}` | expéditeur | | 200 `BidResponse` (suppression logique) |
| `POST /bids/{bidId}/shopping/reception` | voyageur du trajet | `{photoKeys (1 à 4), weightKg, conform, problemReason?, problemComment?}` | 200 `BidResponse` |
| `POST /bids/{bidId}/shopping/stray-arrival` | voyageur du trajet | `{photoKeys? (0 à 4), comment?}` | 200 `BidResponse` |

`problemReason` : `FORBIDDEN_CONTENT`, `MISSING_OR_DIFFERENT`, `DAMAGED`, `OTHER` (obligatoire si `conform` est faux).

## Codes d'erreur (RFC 7807, champ `code`)

- 404 : `feature-disabled` (drapeau éteint), `user-not-found`, `bid-not-found`, `shopping-parcel-not-found`, `shopping-order-not-found`, `shopping-pickup-address-not-found`.
- 403 : `forbidden` (pas le voyageur du trajet, pas l'expéditeur de l'offre).
- 409 : `shopping-consent-locked`, `shopping-orders-locked`, `shopping-reception-not-allowed`, `shopping-already-received`, `shopping-stray-not-allowed` (colis ordinaire, offre ni annulée ni refusée, ou adresse jamais montrée à l'expéditeur), `shopping-stray-already-declared`, `shopping-noshow-not-applicable`, `shopping-handover-by-reception-only`.
- 422 : `shopping-air-only`, `shopping-card-only`, `shopping-value-required`, `shopping-delivery-in-past`, `shopping-delivery-too-late`, `shopping-reception-consent-required`, `shopping-reception-address-required`, `shopping-problem-reason-required`, `shopping-too-many-orders`, `shopping-invalid-currency`, `shopping-invalid-tracking-url`, `invalid-photo-url`, `invalid-photo-key`.

## Drapeau et tâches planifiées
- `YADONY_SHOPPING_ENABLED` (défaut `false`, relayé par `deploy-staging.yml` et `deploy-prod.yml` depuis la variable de dépôt du même nom). Éteint : toutes les routes ci-dessus répondent 404 `feature-disabled`, la création d'un colis achat en ligne est refusée.
- Réglages : `yadony.shopping.min-days-before-departure` (2, `YADONY_SHOPPING_MIN_DAYS`), `yadony.shopping.deferral-max-days` (60), `yadony.shopping.stray-pickup-days` (30).
- Crons (UTC, « - » = jamais, profils de test) : `yadony.shopping.catch-up-cron` (`0 35 * * * *`, rattrapage horaire du report), `yadony.shopping.reminder-cron` (`0 5 * * * *`, rappels J-2 et J-1), `yadony.shopping.expiry-cron` (`0 15 3 * * *`, annulation des reports de plus de 60 jours). **Ils tournent sans condition sur le drapeau** : un achat déjà accepté reste protégé drapeau éteint (ni expiré, ni annulé, ni marqué absent par les tâches existantes, qui excluent le type `SHOPPING`).

## Migrations
- `V430__shopping_parcels.sql` : `bids.parcel_kind` (`STANDARD` par défaut, tous les colis existants), tables `shopping_parcels` et `shopping_orders`, nouvelle provenance de scan `SHOPPING_RECEPTION`.
- `V431__shopping_stray_arrival.sql` : `stray_photo_keys` et `stray_comment` (carton arrivé après l'annulation).
- `V432__shopping_stray_photos_purge.sql` : `stray_photos_purged_at`, marqueur de purge des photos du carton, distinct de `photos_purged_at` (réception).

## Photos et rétention
- `ShoppingPhotoReferenceSource` revendique pour le rapprochement R2 les photos de réception et du carton (`tracking/`) et les captures de commande (`bids/`) tant qu'elles ne sont pas purgées, lignes supprimées en douceur comprises.
- `ShoppingPhotoPurgeParticipant` (nom `shopping`) les efface N jours après la fin du colis (`BidMediaRetention`, mêmes retenues que les photos de suivi), marque chaque groupe (`photos_purged_at`, `stray_photos_purged_at`, `capture_purged_at`) après la suppression R2 réussie (objet absent = supprimé), et écrit l'audit `SHOPPING_PHOTOS_PURGED` (nombre de fichiers seulement). Un colis encore vivant ne perd jamais ses fichiers.

## Notes d'exploitation
- **Éteindre le drapeau alors que des colis shopping existent** bloque les nouveaux accords de réception (404 `feature-disabled` sur `reception-consent`) ; les colis déjà acceptés continuent d'être reportés, rappelés et annulés par les tâches (qui ne dépendent pas du drapeau), mais l'expéditeur et le voyageur ne peuvent plus enregistrer de commande, de réception ni de carton orphelin tant qu'il est éteint.
- **Voyageur qui masque son numéro** : l'adresse est partagée avec l'expéditeur sans téléphone (`phone` nul) ; l'échange passe par la messagerie.
- **Preuves d'un carton orphelin** (photos et commentaire du voyageur) : lisibles pour l'instant dans la base seulement (`shopping_parcels.stray_photo_keys`, `stray_comment`) ; l'alerte admin `SHOPPING_STRAY_<colis>` prévient le support. Aucun écran d'administration dans ce lot.
- **Colis reporté** : le rattachement automatique à un autre trajet du même voyageur (conception, § 6) n'est pas dans ce lot ; un colis reporté reste reçu ou non reçu jusqu'à son annulation par l'expéditeur (sans frais) ou à l'échéance de 60 jours (annulation et remboursement automatiques, alerte au support si le voyageur a déjà reçu l'objet).
- **Remboursement de l'échéance** : le push dit « vous allez être remboursé intégralement » (le remboursement part après l'annulation, par la chaîne de paiement existante).

## Conditions avant d'allumer le drapeau en production
1. **Essai réel avec une carte Wave ou Djamo** sur Shein, Zara et Amazon : l'adresse du voyageur à la caisse, l'acceptation de la carte par le marchand, la livraison d'un vrai colis chez un voyageur de test, la réception, puis le trajet jusqu'au versement.
2. Back déployé en staging et parcours complet rejoué avec l'app jumelle sur un build récent.
3. Variable de dépôt `YADONY_SHOPPING_ENABLED` posée à `true` en dernier, après l'app publiée.

## Tests
- Unitaires et d'intégration (Postgres embarqué) sous `src/test/java/com/yadony/api/shopping/` : création (drapeau éteint, HTTP), accord, visibilité de l'adresse, commandes, réception, remise par la réception seulement, report et rattrapage, rappels, échéance (bornes exactes à la seconde), carton orphelin, rétention des photos.
- Gardes : `ReferenceSourceCoverageIT` (toute colonne qui porte une clé R2 a sa source), `KnowledgeBaseFichesTest` (fiche `achat-en-ligne` FR et EN, mêmes id et route).
