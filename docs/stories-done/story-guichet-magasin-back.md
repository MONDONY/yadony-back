# Guichet des magasins (lot 3a) (Backend)

**Date:** 2026-12-07
**Status:** Complète côté back (portail Yadony Pro, lot 3d, à faire)

## Résumé
Donne au guichet d'un magasin ce qui lui manquait côté back : une recherche unique qui reconnaît n'importe quel colis (numéro DON, URL du QR d'un colis Yadony, URL `/c/…` d'un colis hors Yadony), les colis du magasin des deux types, le journal du jour, et le compte des colis hors Yadony dans « Remettre les N colis ». Aucun nouveau geste : le portail réutilise les endpoints existants. Aucune migration.

## Fichiers créés
- `company/port/ExternalParcelsAtStore.java`, `BidsAtStore.java`, `BidEventsAtStore.java` : ports de lecture (le paquet `company/` n'injecte aucun service d'un autre paquet).
- `externalparcels/ExternalParcelsAtStoreAdapter.java` : adaptateur des colis hors Yadony (listes, recherche par numéro et par empreinte du jeton, compteur du lot, journal), drapeau éteint = vide.
- `tracking/BidsAtStoreAdapter.java`, `tracking/BidEventsAtStoreAdapter.java` : adaptateurs des colis Yadony et de leurs étapes.
- `company/StoreReadAccess.java` : seul droit de lecture d'un magasin (extrait de `StoreParcelQuery`).
- `company/StoreLookupService.java`, `company/StoreJournalService.java`, `company/dto/StoreLookupResponse.java`, `company/dto/StoreJournalEntry.java`.
- `assistant/kb/{fr,en}/guichet-magasin.md` : fiche de l'assistant (la fiche des magasins est à la limite des 2000 caractères du chargeur).

## Fichiers modifiés
- `company/StoreParcelQuery.java`, `dto/StoreParcelResponse.java` : liste fusionnée des deux types, `kind`, `externalParcelId`, `tripParcelCount` complété.
- `company/StoreParcelController.java` : `GET .../lookup` et `GET .../journal`.
- `externalparcels/ExternalParcelRepository.java`, `ExternalParcelEventRepository.java`, `tracking/TrackingEventRepository.java` : requêtes de lecture.
- `common/tracking/TrackingNumbers.java` : `normalize` (fonction pure, déplacée de `MyExternalParcelsService`).
- `ratelimit/RateLimitRule.java` : règle `STORE_LOOKUP`.
- `i18n/messages_{fr,en}.properties` : libellés `store.journal.*`.

## Comment ça fonctionne (pour la maintenance)

### Vue d'ensemble du flux
1. Le portail appelle `GET /company/stores/{storeId}/lookup?q=` avec la saisie brute (lecteur de codes-barres compris).
2. `StoreReadAccess` contrôle le droit (société, ou magasinier ACCEPTED de ce magasin avec KYC vérifié), puis `StoreLookupService` analyse la saisie et interroge les ports.
3. Le colis trouvé est comparé au magasin : `FOUND` avec les gestes possibles, `OTHER_STORE` (même société), sinon `NOT_FOUND`.
4. Le portail fait ensuite le geste par les endpoints existants.

### Points d'entrée API
- `GET /company/stores/{storeId}/parcels?tab=TO_RECEIVE|TO_DELIVER&q=&page=&size=` : liste fusionnée (existant, étendu).
- `GET /company/stores/{storeId}/lookup?q=` : recherche unique, 200 toujours (`FOUND`, `OTHER_STORE`, `NOT_FOUND`).
- `GET /company/stores/{storeId}/journal?date=YYYY-MM-DD` : journal du jour du magasin.
- Rôle : `hasAnyRole('SENDER','TRAVELER')` au niveau du contrôleur ; le contrôle réel est dans `StoreReadAccess` (403 `wrong-store`, 403 `storekeeper-kyc-required`, 404 `store-not-found` drapeau éteint ou magasin inconnu).

### Entités JPA impliquées
- Lecture seule de `external_parcels`, `external_parcel_events` (`store_id`), `tracking_events` (`store_id`, V416), `bids`, `announcements` (`departure_store_id`, `arrival_store_id`, `traveler_id` = société), `company_stores` (`timezone`).

### Logique métier critique
- **Analyse de la saisie** : retours chariot retirés, `trim` ; `…/tracking/{uuid}/scan` (l'identifiant est lu dans le chemin, hôte et `?k=` ignorés) cherche l'offre par identifiant ; `…/c/{jeton 43 car.}` cherche par empreinte (le jeton n'est jamais journalisé) ; sinon `TrackingNumbers.normalize` puis offre, puis colis hors Yadony. Au-delà de 2048 caractères : `NOT_FOUND`.
- **Ce que la recherche révèle** : colis d'une autre société = `NOT_FOUND` (comme un numéro inconnu) ; colis de la société qui ne concerne pas ce magasin = `OTHER_STORE` avec `kind` et le nom du magasin du prochain geste (départ tant que le colis y attend, sinon arrivée), rien d'autre. Offres `PENDING` et `REJECTED` : `NOT_FOUND`.
- **Côté** : le départ prime tant que le colis y attend (même magasin aux deux bouts), puis l'arrivée. Actions : Yadony DEPARTURE `ACCEPTED` = `RECEIVE`, `HANDED_OVER` sans TRANSIT = `HAND_OVER` ; ARRIVAL en route sans STORE_ARRIVAL = `MARK_ARRIVED`, `ARRIVED` = `DELIVER_WITH_CODE` ; hors Yadony `AT_DEPARTURE_STORE` = `HAND_OVER`, `WITH_TRAVELER` = `MARK_ARRIVED`, `ARRIVED` = `DELIVER`.
- **Liste fusionnée** : sans colis hors Yadony, la page est celle de la requête SQL d'avant. Avec : les `(p+1)*size` premiers colis Yadony et tous les colis hors Yadony (500 au plus par côté) sont fusionnés en gardant l'ordre de chaque liste (pas de retri Java des colis Yadony : collation de la base), puis la page est découpée.
- **Journal** : jour de minuit à minuit dans `company_stores.timezone` (fuseau illisible : UTC), 25 h un jour de changement d'heure ; sources : `tracking_events.store_id` et `external_parcel_events.store_id` ; 500 lignes au plus.
- **Colis hors Yadony** : drapeau `yadony.external-parcels.enabled` éteint = les ports rendent vide, jamais d'erreur.

### Events Spring publiés / écoutés
Aucun (lecture seule).

### Pièges et points d'attention
- `Map.of().get(null)` lève une exception : un auteur de geste nul est géré à part dans le journal.
- Les noms des colis hors Yadony sont chiffrés en base : la recherche `q` se fait sur les colis lus (bornés), pas en SQL.
- La fiche `magasins-magasiniers` est à 1995 caractères sur 2000 : toute addition passe par une autre fiche.
- Un titre de fiche ne peut pas contenir « : » (YAML).

## Critères d'acceptation couverts
- [x] Saisie de lecteur de codes-barres (retour chariot, espaces, minuscules) = le numéro : `StoreLookupServiceTest`, `StoreGuichetIntegrationTest`.
- [x] URL du QR d'un autre environnement ou avec `?k=` : identifiant lu dans le chemin.
- [x] Autre magasin de la même société = `OTHER_STORE` avec le nom ; autre société = `NOT_FOUND`.
- [x] Journal à cheval sur minuit : jour du fuseau du magasin (`StoreJournalServiceTest`, `StoreGuichetIntegrationTest`).
- [x] Drapeau des colis hors Yadony éteint : URL `/c/…` = `NOT_FOUND`, liste et journal sans colis hors Yadony, aucun 404 (`StoreGuichetExternalOffIntegrationTest`).

## Tests
- Classes ajoutées : `ExternalParcelsAtStoreAdapterTest` (11), `StoreLookupServiceTest` (19), `StoreJournalServiceTest` (11), `StoreGuichetIntegrationTest` (18, PostgreSQL embarqué), `StoreGuichetExternalOffIntegrationTest` (3), `BidsAtStoreAdapterTest` (5), `BidEventsAtStoreAdapterTest` (2).
- Classes étendues : `StoreParcelQueryTest` (34), `StoreParcelControllerIntegrationTest` (14), `TrackingNumbersTest`, `RateLimitInterceptorTest`.
- Exécutés par classes ciblées ; la suite complète (`./mvnw test`) est celle de la CI de la PR.
- 334 tests exécutés (classes ciblées, avec les tests de l'assistant et des libellés), 0 rouge. Couverture JaCoCo (instructions) des classes du lot : `StoreLookupService` 100 %, `StoreJournalService` 99 %, `StoreReadAccess` 100 %, `StoreParcelQuery` 97 %, `ExternalParcelsAtStoreAdapter` 99 %, `BidsAtStoreAdapter` 100 %, `BidEventsAtStoreAdapter` 100 %, `TrackingNumbers` 100 %. La couverture globale du dépôt (≥ 90 %) se lit sur la CI de la PR.

## Décisions techniques
- Ports dans `company/port/`, adaptateurs dans le paquet qui possède les données (`externalparcels/`, `tracking/`).
- `normalize` dans `common/tracking/TrackingNumbers` (existant, partagé par les deux types de colis), pas de `Utils`.
- Règle de débit `STORE_LOOKUP` (120/min par compte) : aucune règle de recherche existante ne convient (`/tracking/search` n'a que la règle générale par compte).
- `AT_DEPARTURE_STORE` (côté départ) est dans `toReceive`, comme les colis Yadony reçus au magasin (« à remettre au voyageur ») : un même onglet pour les deux types.
