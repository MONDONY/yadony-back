# Guichet des magasins : back (lot 3a) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Donner au guichet d'un magasin (portail Yadony Pro, lot 3d) ce qui lui manque côté back : reconnaître n'importe quel colis à partir d'une saisie unique (numéro DON, URL du QR d'un colis Yadony, URL `/c/…` d'un colis hors Yadony), lister les colis du magasin des deux types, lire le journal du jour, et compter les colis hors Yadony dans « Remettre les N colis ».

**Architecture:** Tout part du paquet `company/` (magasin, droits du magasinier). Il lit les colis Yadony et hors Yadony par des ports (`company/port/*`) implémentés dans `tracking/`/`matching/` et `externalparcels/`, jamais par injection croisée. Aucun nouveau geste : le portail réutilise les endpoints existants (`POST /tracking/events` DEPART et `STORE_ARRIVAL`, `POST /tracking/{bidId}/confirm-delivery`, lot `handover-to-carrier`, `POST /external-parcels/{id}/handover|arrive|deliver`, `POST /announcements/{id}/external-parcels` pour un nouveau colis au comptoir).

**Tech Stack:** Spring Boot 3.4, Java 21, PostgreSQL 16, Flyway, JUnit 5, MockMvc.

**Spec:** `docs/superpowers/specs/2026-12-03-outils-societe-pro-design.md` section 5 (guichet : « champ de saisie unique », onglets Réception, Remise, Livraison, journal du jour, lots, « Reconnaît les deux types de colis (endpoint `lookup` qui accepte URL de QR bid, URL `/c/…` ou numéro). `StoreParcelQuery` étendu avec `kind` (APP, EXTERNAL) ») et mises à jour du 06/12.

## Global Constraints

- Drapeaux : `yadony.company.stores.enabled` éteint → 404 `feature-disabled` (existant, `CompanyCaller.requireStoresEnabled`) ; colis hors Yadony seulement si `yadony.external-parcels.enabled` est allumé (sinon le guichet ne voit que des colis Yadony, sans erreur).
- Droits : la société, ou un magasinier `ACCEPTED` de ce magasin avec KYC vérifié (règle existante de `StoreParcelQuery` : 403 `wrong-store` sinon).
- La recherche ne révèle rien hors du magasin : un colis qui ne concerne pas ce magasin rend `{"match": "OTHER_STORE"}` avec le nom de son magasin seulement s'il appartient à la même société, sinon `NOT_FOUND` (même réponse qu'un numéro inconnu).
- Jeton `/c/…` : comparé par son empreinte (`ExternalParcelTokens.hash`), jamais journalisé.
- RFC 7807, soft delete, audit_log immuable, pas d'injection entre paquets, tests obligatoires, couverture ≥ 90 %.
- Commits en français sans Co-Authored-By, terminés par `Claude-Session: https://claude.ai/code/session_01BMTrmyjrG9csjbD6YHU1wi`.

## Review Focus

1. Saisie d'un lecteur de codes-barres avec retour chariot, espaces ou minuscules (« don 77b1mn3p ») : reconnue comme le numéro (test lookup).
2. URL du QR d'un colis Yadony d'un autre environnement (staging vs prod) ou avec `?k=` : l'identifiant est lu dans le chemin `/tracking/{uuid}/scan` quel que soit l'hôte (test).
3. Magasinier d'un autre magasin de la même société : `OTHER_STORE` avec le nom du bon magasin (cas de la maquette « Ce colis part de La Guillotière, Lyon ») ; d'une autre société : `NOT_FOUND` (test).
4. Journal d'un jour à cheval sur minuit : le jour est celui du fuseau du magasin (`company_stores.timezone`), pas UTC (test).
5. Drapeau des colis hors Yadony éteint : lookup d'une URL `/c/…` → `NOT_FOUND`, liste et journal sans colis hors Yadony, aucun 404 global (test).

---

## Task 1 : ports de lecture des colis hors Yadony pour `company/`

**Files:**
- Create: `src/main/java/com/yadony/api/company/port/ExternalParcelsAtStore.java` (interface), `src/main/java/com/yadony/api/externalparcels/ExternalParcelsAtStoreAdapter.java`
- Modify: `externalparcels/ExternalParcelRepository.java` (requêtes)
- Test: `src/test/java/com/yadony/api/externalparcels/ExternalParcelsAtStoreAdapterTest.java` (intégration, base de test)

**Interfaces (Produces):**
```java
public interface ExternalParcelsAtStore {
    record ExternalAtStore(UUID id, String trackingNumber, String contentCategory, BigDecimal weightKg,
                           String senderShortName, String recipientShortName, String status,
                           UUID announcementId, String side /* DEPARTURE|ARRIVAL */) {}
    List<ExternalAtStore> toReceive(UUID storeId, String q);      // ARRIVAL : WITH_TRAVELER sur les trajets dont le magasin d'arrivée est storeId
    List<ExternalAtStore> toDeliver(UUID storeId, String q);      // ARRIVAL : ARRIVED ; DEPARTURE : AT_DEPARTURE_STORE (à remettre au voyageur)
    Optional<ExternalAtStore> byTrackingNumber(String normalized);
    Optional<ExternalAtStore> byPublicToken(String token);       // par empreinte
    Map<UUID, Integer> countAtDepartureStore(Collection<UUID> announcementIds);
    List<JournalLine> journal(UUID storeId, Instant from, Instant to);
    record JournalLine(Instant at, UUID parcelId, String trackingNumber, String step, UUID actorId) {}
}
```
Drapeau éteint : toutes les méthodes rendent vide. `q` filtre sur numéro, nom court expéditeur ou destinataire, insensible à la casse.

- [ ] Step 1 : tests : chaque méthode sur des colis de deux magasins et deux sociétés ; drapeau éteint → vide ; jeton cherché par empreinte ; colis anonymisé : noms courts nuls.
- [ ] Step 2 : `./mvnw test -Dtest=ExternalParcelsAtStoreAdapterTest` → FAIL. Step 3 : implémenter. Step 4 : PASS.
- [ ] Step 5 : commit `feat(company): port de lecture des colis hors Yadony d'un magasin`.

## Task 2 : colis d'un magasin des deux types

**Files:**
- Modify: `company/StoreParcelQuery.java`, `company/dto/StoreParcelResponse.java`, `company/StoreParcelController.java`
- Test: `StoreParcelQueryTest`, `StoreParcelControllerIntegrationTest` (existants ou à créer)

**Interfaces:** `StoreParcelResponse` gagne `String kind` (`APP` | `EXTERNAL`) et `UUID externalParcelId` (nul pour `APP` ; `bidId` nul pour `EXTERNAL`) ; champs ajoutés en fin, `@JsonInclude(NON_NULL)` sur les deux identifiants pour ne rien casser chez les clients actuels. `tripParcelCount` compte aussi les colis hors Yadony au magasin de départ (`countAtDepartureStore`). `canNotifyRecipient` vaut vrai pour un colis hors Yadony `ARRIVED` (le partage passe par `GET /external-parcels/{id}/share`, déjà ouvert à l'équipe du trajet). Tri inchangé (les colis hors Yadony suivent la même clé de tri que les colis Yadony : date de départ, puis numéro). La pagination porte sur la liste fusionnée.

- [ ] Step 1 : tests : liste mêlée avec `kind`, pagination sur l'ensemble, recherche `q` sur les deux types, `tripParcelCount` avec colis hors Yadony, drapeau éteint = liste d'avant à l'identique (JSON sans les nouveaux champs pour un colis Yadony hormis `kind`).
- [ ] Step 2 → 5 : FAIL, implémenter, PASS, commit `feat(company): colis hors Yadony dans les colis du magasin`.

## Task 3 : recherche unique du guichet (`lookup`)

**Files:**
- Create: `company/StoreLookupService.java`, `company/dto/StoreLookupResponse.java`, `company/port/BidsAtStore.java` (+ adaptateur dans `matching/` ou `tracking/`, celui qui possède `BidRepository`)
- Modify: `company/StoreParcelController.java` (`GET /company/stores/{storeId}/lookup?q=`)
- Test: `StoreLookupServiceTest`, test d'intégration du contrôleur

**Interfaces:**
```java
public record StoreLookupResponse(String match /* FOUND|OTHER_STORE|NOT_FOUND */, String kind /* APP|EXTERNAL */,
        UUID bidId, UUID externalParcelId, String trackingNumber, String status, String side,
        UUID announcementId, String routeLabel, String senderShortName, String recipientShortName,
        String otherStoreName, List<String> actions /* RECEIVE, HAND_OVER, MARK_ARRIVED, DELIVER_WITH_CODE, DELIVER */) {}
```
Analyse de `q` (algorithme, à tester un par un) : `trim`, retire `\r\n` ; si l'URL contient `/c/{jeton}` → recherche par jeton ; si elle contient `/tracking/{uuid}/scan` → bid par identifiant ; sinon normalisation du numéro (`MyExternalParcelsService.normalize`, à déplacer dans `common/` si deux paquets en ont besoin) → bid par numéro puis colis hors Yadony par numéro. `actions` dépend du côté et du statut : DEPARTURE + colis Yadony accepté non reçu → `RECEIVE` ; DEPARTURE + reçu au magasin → `HAND_OVER` ; ARRIVAL + en route → `MARK_ARRIVED` ; ARRIVAL + arrivé → `DELIVER_WITH_CODE` (Yadony) ou `DELIVER` (hors Yadony, sans code). Limite : réutiliser la règle de débit des recherches existante (`RateLimitRule`, chercher celle de `/tracking/search`) pour `lookup`.

- [ ] Step 1 : tests des cinq lignes du Review Focus + chaque `actions` + colis d'une autre société = `NOT_FOUND`.
- [ ] Step 2 → 5 : FAIL, implémenter, PASS, commit `feat(company): recherche unique du guichet`.

## Task 4 : journal du jour du magasin

**Files:**
- Create: `company/StoreJournalService.java`, `company/dto/StoreJournalEntry.java`, `company/port/BidEventsAtStore.java` (+ adaptateur côté `tracking/`)
- Modify: `company/StoreParcelController.java` (`GET /company/stores/{storeId}/journal?date=YYYY-MM-DD`, `date` facultative = aujourd'hui dans le fuseau du magasin)
- Test: `StoreJournalServiceTest`, test d'intégration

**Interfaces:** `StoreJournalEntry(Instant at, String kind, UUID bidId, UUID externalParcelId, String trackingNumber, String step, String stepLabel, String actorFirstName)` ; tri décroissant par `at` ; 500 lignes au plus. Lignes : événements de suivi des colis Yadony faits à ce magasin (`tracking_events` avec le magasin, voir `CompanyMemberRepository` activité) et événements des colis hors Yadony faits par un membre du magasin ou la société sur un trajet de ce magasin (`external_parcel_events`). `stepLabel` FR/EN via `messages_*.properties`, sans tiret cadratin.

- [ ] Step 1 : tests : deux types mêlés et triés, jour dans le fuseau du magasin (cas minuit), autre magasin exclu, magasinier d'un autre magasin 403 `wrong-store`.
- [ ] Step 2 → 5 : FAIL, implémenter, PASS, commit `feat(company): journal du jour du magasin`.

## Task 5 : fiche assistant, story, vérification

- [ ] Step 1 : fiche assistant FR/EN : compléter la fiche des magasins existante (`assistant/kb/*/` : chercher l'id des magasins) avec le guichet (saisie unique, deux types de colis, journal du jour), sans route d'app nouvelle.
- [ ] Step 2 : story `docs/stories-done/story-guichet-magasin-back.md`.
- [ ] Step 3 : `./mvnw test` complet (instables connus : `StripeOutsideTransactionIT`, `DeliveryTransferConcurrencyIT`, à relancer seuls), couverture ≥ 90 %.
- [ ] Step 4 : commit `docs: story guichet du magasin (back)`.
