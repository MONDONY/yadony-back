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
- adresse et nom sur le colis **visibles de l'expéditeur seulement après paiement** (colis accepté), à la lecture du colis seulement (jamais dans une liste) ; le téléphone du voyageur ne sort que par `GET /bids/{bidId}/contact` ;
- commandes enregistrées par l'expéditeur (plusieurs possibles) ;
- réception par le voyageur (photos, poids réel, conforme ou problème) : conforme, elle remplace le scan QR du départ ;
- report au départ du trajet (ni expiré, ni annulé, ni marqué absent), rattrapage horaire, rappels J-2 et J-1, annulation sans frais d'un colis reporté (sans compter dans la fiabilité, sauf le voyageur qui a avancé lui-même le départ), annulation automatique avec remboursement après 60 jours ;
- après une réception conforme, l'expéditeur n'annule plus depuis l'app (409 `shopping-cancel-after-reception`) ;
- carton orphelin : déclaré par le voyageur, ou signalé automatiquement quand le colis se termine (annulation, refus, trajet annulé, échéance) alors que l'achat reçu est chez le voyageur ; push à l'expéditeur, alerte au support ; fiche close (`CLOSED`) à la fin de tout colis achat en ligne ;
- conservation et purge des photos de réception, des photos du carton orphelin et des captures de commande ;
- fiche de l'assistant FR et EN `achat-en-ligne`, avec renvoi depuis `remise-colis` et `annuler-envoi`.

## Ce que l'app doit implémenter
1. **Drapeau et réglages** : lire `GET /config/shopping-enabled` (public) : `{"enabled": bool, "minDaysBeforeDeparture": int, "deferralMaxDays": int, "strayPickupDays": int}`. Éteint, ne pas proposer « Je l'achète en ligne » : seule la **création** répond 404 `feature-disabled`. Un achat déjà créé reste entièrement utilisable drapeau éteint (accord, commandes, réception, carton orphelin). Les textes et le choix de date lisent les trois réglages, jamais une valeur en dur.
2. **Création** : à l'étape 2 du parcours en 4 écrans, choix « J'ai déjà le colis » / « Je l'achète en ligne ». Pour un achat en ligne, envoyer le bloc `shopping` `{merchantCode, merchantName, expectedDeliveryDate}` dans les trois requêtes de création existantes (`POST /bids/checkout`, `POST /announcements/{announcementId}/bids`, `POST /announcements/{announcementId}/bids/negotiation`) avec `parcelValue` obligatoire et paiement `STRIPE`. Griser l'option si le trajet n'est pas en avion, n'accepte pas la carte ou a un magasin de départ (422 `shopping-store-trip-not-supported`). Date de livraison au moins `minDaysBeforeDeparture` jours avant le départ.
3. **Accord du voyageur** : feuille ouverte une seule fois, à son premier geste positif (contre-offre, accord, acceptation) : adresse de son carnet ou nouvelle adresse, nom sur le colis, case cochée → `PUT /bids/{bidId}/shopping/reception-consent`. Sans cet accord, la contre-offre ou l'acceptation répond 422 `shopping-reception-consent-required`. Modifiable tant que le colis n'est pas accepté (409 `shopping-consent-locked` ensuite).
4. **Fiche du colis** : lire `BidResponse.parcelKind` (`STANDARD` ou `SHOPPING`) et `BidResponse.shopping` (`ShoppingView`). `receptionAddress` (`label, street, extra, postalCode, city, country, recipientName`, **sans téléphone**) n'arrive à l'expéditeur qu'une fois le colis accepté (`ACCEPTED` à `ARRIVED`) et **seulement dans la réponse d'un colis isolé** (`GET /bids/{bidId}` et les réponses des routes qui agissent sur ce colis) : les listes (`GET /bids/me`, pages, listes d'un trajet) portent tout le reste avec `receptionAddress` nul pour l'expéditeur. Le voyageur lit son adresse partout. Carte « Livrer chez [prénom] » avec « Copier » et « Tout copier ». La ligne « copier le téléphone » appelle `GET /bids/{bidId}/contact` (sortie unique et auditée du numéro, ouverte à l'expéditeur de `ACCEPTED` à `ARRIVED`) ; si le voyageur a masqué son numéro, dire à l'expéditeur d'indiquer **son propre numéro** à la caisse du marchand. `state` vaut `CLOSED` une fois le colis terminé (annulé, refusé, expiré, livré) : la réception, le report et le carton restent lisibles.
5. **Commandes** : « J'ai passé commande » → `POST /bids/{bidId}/shopping/orders` ; corriger `PUT …/orders/{orderId}` ; retirer `DELETE …/orders/{orderId}`. La capture facultative est téléversée avant par `POST /bids/photos` (multipart `file`, réponse `{key}` sous `bids/{senderId}/`).
6. **Réception** (voyageur) : photos téléversées par `POST /storage/upload/tracking?bidId={bidId}` (clés sous `tracking/{bidId}/`), puis `POST /bids/{bidId}/shopping/reception`. Poids réel supérieur au poids prévu : proposer le supplément existant. Colis reporté : la réception est enregistrée mais le colis n'est pas remis. **Réception non conforme** : le colis reste `ACCEPTED` ; le voyageur peut refaire une réception conforme après échange, ou refuser le colis avec la route existante `POST /bids/{bidId}/refuse-parcel` (transport remboursé à l'expéditeur). Les photos de chaque envoi s'ajoutent (huit au plus, les plus récentes) : celles du problème restent visibles après la réception conforme.
7. **Carton orphelin** (voyageur) : bouton « Je l'ai reçu » affiché si et seulement si `shopping.strayDeclarable` est vrai (calculé par le serveur, voyageur du trajet seulement) → `POST /bids/{bidId}/shopping/stray-arrival` (photos facultatives, même téléversement que la réception). `shopping.strayArrivalAt` (servi aux deux parties) dit que le carton est signalé, par le voyageur ou automatiquement.
8. **Annulation** : après une réception conforme (`shopping.reception.conform` vrai), ne plus proposer l'annulation à l'expéditeur (409 `shopping-cancel-after-reception` sur `PUT /bids/{bidId}/cancel` et `POST /bids/{bidId}/cancel-after-handover`) : il passe par « Signaler un problème ». Le voyageur garde ses annulations. Un colis reporté et pas reçu s'annule sans frais et ne compte pas dans la fiabilité (pour le voyageur, une fois l'heure de départ prévue passée).
9. **Absences** : ne jamais proposer « Signaler une absence » sur un colis `SHOPPING` (409 `shopping-noshow-not-applicable`). Pas de scan ni de déclaration de remise non plus : la remise passe par la réception (409 `shopping-handover-by-reception-only`).
10. **Discussion de prix** : les réponses `BidNegotiationResponse` portent `parcelKind`, `shoppingMerchantName`, `shoppingExpectedDeliveryDate`, `shoppingConsentGiven`, `shoppingParcelValue` et `shoppingParcelValueCurrency` (valeur de l'achat telle que l'offre la stocke : « boutique, valeur, date »), jamais l'adresse.
11. **Notifications** : nouveaux types `SHOPPING_FIRST_ORDER`, `SHOPPING_RECEIVED`, `SHOPPING_PROBLEM`, `SHOPPING_DEFERRED`, `SHOPPING_DEFERRED_TRAVELER`, `SHOPPING_REMINDER`, `SHOPPING_DEFERRAL_EXPIRED`, `SHOPPING_DEFERRAL_EXPIRED_TRAVELER`, `SHOPPING_STRAY_ARRIVAL`, tous avec renvoi vers la fiche du colis. `SHOPPING_REMINDER` suit les réglages « Mes envois » / « Mes trajets » (pas « Rappels et conseils »).
12. **Version minimale** : une app plus ancienne ne sait pas donner l'accord de réception et propose encore le QR et la déclaration d'absence, qui répondent 409 sur un achat en ligne. Exiger la version de l'app jumelle (mise à jour depuis l'app) **avant** d'allumer le drapeau.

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

- 404 : `feature-disabled` (drapeau éteint, création seulement), `user-not-found`, `bid-not-found`, `shopping-parcel-not-found`, `shopping-order-not-found`, `shopping-pickup-address-not-found`.
- 403 : `forbidden` (pas le voyageur du trajet, pas l'expéditeur de l'offre).
- 409 : `shopping-consent-locked`, `shopping-orders-locked`, `shopping-reception-not-allowed`, `shopping-already-received`, `shopping-stray-not-allowed` (colis ordinaire, offre ni annulée ni refusée, ou adresse jamais montrée à l'expéditeur), `shopping-stray-already-declared`, `shopping-noshow-not-applicable`, `shopping-handover-by-reception-only`, `shopping-cancel-after-reception` (expéditeur, après une réception conforme).
- 422 : `shopping-air-only`, `shopping-store-trip-not-supported` (trajet avec magasin de départ), `shopping-card-only`, `shopping-value-required`, `shopping-delivery-in-past`, `shopping-delivery-too-late`, `shopping-reception-consent-required`, `shopping-reception-address-required`, `shopping-problem-reason-required`, `shopping-too-many-orders`, `shopping-invalid-currency`, `shopping-invalid-tracking-url`, `invalid-photo-url`, `invalid-photo-key`.

## Drapeau et tâches planifiées
- `YADONY_SHOPPING_ENABLED` (défaut `false`, relayé par `deploy-staging.yml` et `deploy-prod.yml` depuis la variable de dépôt du même nom). Il ne ferme que la **création** d'un colis achat en ligne (404 `feature-disabled`). Les routes qui agissent sur un achat existant (accord, commandes, réception, carton orphelin) répondent quel que soit le drapeau, avec leurs réponses habituelles pour un colis ordinaire ou inconnu (404, 409).
- Réglages : `yadony.shopping.min-days-before-departure` (2, `YADONY_SHOPPING_MIN_DAYS`), `yadony.shopping.deferral-max-days` (60), `yadony.shopping.stray-pickup-days` (30).
- Crons (UTC, « - » = jamais, profils de test) : `yadony.shopping.catch-up-cron` (`0 35 * * * *`, rattrapage horaire du report), `yadony.shopping.reminder-cron` (`0 5 * * * *`, rappels J-2 et J-1), `yadony.shopping.expiry-cron` (`0 15 3 * * *`, annulation des reports de plus de 60 jours). **Ils tournent sans condition sur le drapeau** : un achat déjà accepté reste protégé drapeau éteint (ni expiré, ni annulé, ni marqué absent par les tâches existantes, qui excluent le type `SHOPPING`).

## Migrations
- `V430__shopping_parcels.sql` : `bids.parcel_kind` (`STANDARD` par défaut, tous les colis existants), tables `shopping_parcels` et `shopping_orders`, nouvelle provenance de scan `SHOPPING_RECEPTION`.
- `V431__shopping_stray_arrival.sql` : `stray_photo_keys` et `stray_comment` (carton arrivé après l'annulation).
- `V432__shopping_stray_photos_purge.sql` : `stray_photos_purged_at`, marqueur de purge des photos du carton, distinct de `photos_purged_at` (réception).

## Photos et rétention
- `ShoppingPhotoReferenceSource` revendique pour le rapprochement R2 les photos de réception et du carton (`tracking/`) et les captures de commande (`bids/`) tant qu'elles ne sont pas purgées, lignes supprimées en douceur comprises.
- Les photos de réception s'ajoutent d'un envoi à l'autre (problème signalé puis réception conforme), sans doublon, huit au plus (les plus récentes) : aucune photo envoyée ne perd sa référence.
- `ShoppingPhotoPurgeParticipant` (nom `shopping`) les efface N jours après la fin du colis (`BidMediaRetention`, mêmes retenues que les photos de suivi), marque chaque groupe (`photos_purged_at`, `stray_photos_purged_at`, `capture_purged_at`) après la suppression R2 réussie (objet absent = supprimé), et écrit l'audit `SHOPPING_PHOTOS_PURGED` (nombre de fichiers seulement). Un colis encore vivant ne perd jamais ses fichiers. Les photos du carton orphelin attendent en plus `stray_arrival_at` + max(rétention, `strayPickupDays`) jours : leur déclaration ne touche pas l'offre, terminée parfois bien avant.

## Notes d'exploitation
- **Éteindre le drapeau alors que des colis shopping existent** ne ferme que la création de nouveaux achats : les achats déjà créés continuent leur parcours (accord, commandes, réception, carton orphelin) et les tâches planifiées (report, rappels, échéance) tournent sans condition sur le drapeau.
- **Téléphone du voyageur** : jamais dans `ShoppingView`. L'app le lit par `GET /bids/{bidId}/contact` (audité, réglage « masquer mon numéro » respecté) ; numéro masqué : l'expéditeur indique le sien à la caisse et l'échange passe par la messagerie.
- **Fin d'un achat en ligne** (`ShoppingBidClosedListener`, après le commit, une transaction par colis) : sur `BidRejectedEvent` (annulations par l'une ou l'autre partie, l'équipe, le système, refus d'une demande), `ParcelRefusedEvent`, `TripCancelledEvent` (par colis, annulation après remise comprise), `BidExpiredOnDepartureEvent` et `DeliveryConfirmedEvent`, la fiche passe `CLOSED` (réception, report, carton et clés de photos gardés). Si l'achat avait été reçu et que le colis ne partira plus (annulé ou refusé), le carton est signalé une seule fois (`stray_arrival_at`, audit `SHOPPING_STRAY_FLAGGED` sans acteur, `ShoppingStrayArrivalEvent` : push à l'expéditeur, alerte `SHOPPING_STRAY_<colis>` au support), par le même code que l'échéance des 60 jours (`ShoppingParcelClosure`), sans double alerte. Le voyageur qui annule après la remise garde aussi la procédure de retour existante.
- **Après une réception conforme**, l'expéditeur ne peut plus annuler (409 `shopping-cancel-after-reception`, avant toute écriture) : le support traite sa demande (« Signaler un problème »).
- **Fiabilité** : annuler un achat reporté ne compte pas pour l'expéditeur, ni pour le voyageur une fois l'heure de départ prévue passée ; un achat accepté pas reporté compte comme un colis ordinaire. Le voyageur qui se retire avant l'heure prévue d'un achat reporté par un départ qu'il a lui-même avancé (autre colis scanné en transit, arrivée marquée) est compté comme d'habitude.
- **Décision admin « remis »** sur un litige d'un achat en ligne : ignorée (WARN avec l'identifiant du colis), la remise passe par la réception du voyageur seulement.
- **Journaux** : un échec de report, de rattrapage, de rappel, d'échéance ou de clôture est journalisé avec l'identifiant et le type d'erreur seuls (jamais le message : une violation de contrainte cite la ligne, rue et nom compris).
- **Preuves d'un carton orphelin** (photos et commentaire du voyageur) : lisibles pour l'instant dans la base seulement (`shopping_parcels.stray_photo_keys`, `stray_comment`) ; l'alerte admin `SHOPPING_STRAY_<colis>` prévient le support. Aucun écran d'administration dans ce lot.
- **Colis reporté** : le rattachement automatique à un autre trajet du même voyageur (conception, § 6) n'est pas dans ce lot ; un colis reporté reste reçu ou non reçu jusqu'à son annulation (sans frais par l'expéditeur tant qu'il n'est pas reçu) ou à l'échéance de 60 jours (annulation et remboursement automatiques, alerte au support si le voyageur a déjà reçu l'objet).
- **Remboursement de l'échéance** : le push dit « vous allez être remboursé intégralement » (le remboursement part après l'annulation, par la chaîne de paiement existante).

## Conditions avant d'allumer le drapeau en production
1. **Essai réel avec une carte Wave ou Djamo** sur Shein, Zara et Amazon : l'adresse du voyageur à la caisse, l'acceptation de la carte par le marchand, la livraison d'un vrai colis chez un voyageur de test, la réception, puis le trajet jusqu'au versement.
2. Back déployé en staging et parcours complet rejoué avec l'app jumelle sur un build récent.
3. **Version minimale de l'app exigée avant d'allumer** : une app plus ancienne ne sait pas donner l'accord de réception et propose encore le QR et la déclaration d'absence, qui répondent 409 sur un achat en ligne.
4. Variable de dépôt `YADONY_SHOPPING_ENABLED` posée à `true` en dernier, après l'app publiée.

## Tests
- Suite complète avant la vague de corrections (5d0d39595) : **21 112 tests, 0 échec** ; couverture JaCoCo **96,48 %** globale, **96,74 %** sur `shopping/`.
- Vague de corrections (revue finale), rejouée sur la branche finale : `./mvnw test -Dtest='Shopping*,Bid*Test,Bid*IT,BidNegotiation*,Cancellation*,Tracking*Test,HandoverDeclaration*,AdminParcelDecision*,Notification*Test,NoShow*,AnnouncementCompletion*,KnowledgeBase*,ReferenceSourceCoverageIT,*MessagesTest,*I18n*'` → **3 730 tests, 0 échec, 0 erreur, 1 ignoré** (`BidEntityMigrationTest`, ignoré d'origine), 34 min 37 s. La suite complète et la couverture ne sont pas rejouées ici : la CI de la PR les rejoue.
- Unitaires et d'intégration (Postgres embarqué) sous `src/test/java/com/yadony/api/shopping/` : création (drapeau éteint, HTTP, magasin de départ), accord, visibilité de l'adresse (détail, listes, jamais de téléphone), commandes, réception (photos ajoutées), remise par la réception seulement, report et rattrapage, rappels, échéance (bornes exactes à la seconde), carton orphelin (déclaration, signalement à la fin du colis, bouton servi par le serveur), annulation après réception, fiabilité, fiche close, rétention des photos (délai de retrait du carton), journaux sans donnée personnelle, drapeau limité à la création.
- Gardes : `ReferenceSourceCoverageIT` (toute colonne qui porte une clé R2 a sa source), `KnowledgeBaseFichesTest` (fiche `achat-en-ligne` FR et EN, mêmes id et route), `NotificationPrefsClassificationTest` (`SHOPPING_REMINDER` avec le colis engagé).
