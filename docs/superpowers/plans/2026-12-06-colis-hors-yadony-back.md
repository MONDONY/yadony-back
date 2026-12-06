# Colis hors Yadony (back) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Permettre à tout voyageur d'enregistrer, sur un de ses trajets en kilos, un colis confié hors Yadony (photo, poids, nature, nom et téléphone de l'expéditeur et du destinataire, sans prix ni code), suivi par étapes, consultable par un lien public `/c/{token}`, rattachable aux comptes dont le téléphone de confiance correspond, et relancé par une question bloquante 24 h après l'arrivée tant qu'il n'est pas déclaré livré.

**Architecture:** Nouveau paquet `externalparcels/` (une feature = un paquet), table `external_parcels` + `external_parcel_events` (V421). Aucun lien avec `bids`, paiements, commission, litiges. Les autres paquets sont consultés par des **ports** (interfaces dans le paquet appelant, adaptateurs dans le paquet propriétaire, comme `TripArrivalPort` / `TripArrivalAdapter`) et des **événements Spring** (`TripArrivedEvent`, `UserRegisteredEvent`, `UserPhoneAttachedEvent`). Drapeau `YADONY_EXTERNAL_PARCELS_ENABLED`, éteint par défaut : drapeau éteint = 404 `feature-disabled` sur tous les endpoints du paquet et aucun effet sur les flux existants.

**Tech Stack:** Spring Boot 3.4, Java 21, PostgreSQL 16, Flyway, JPA, Thymeleaf, JUnit 5 + MockMvc + zonky EmbeddedPostgres.

**Spec:** `docs/superpowers/specs/2026-12-03-outils-societe-pro-design.md` (VALIDÉ le 06/12, avec ses mises à jour des 06/12 qui priment sur le corps du texte : pas de code de retrait, SMS et WhatsApp depuis le téléphone du voyageur, noms obligatoires). Maquettes : https://claude.ai/artifact/DPZvHDAWhrMjs1TD2o7Qfz (page « Colis hors Yadony »).

## Global Constraints

- Migrations : **V421** et suivantes seulement ; ne jamais modifier une migration existante ; `audit_log` immuable.
- Soft delete (`@Where(clause = "deleted_at IS NULL")`, `BaseEntity`), RFC 7807 via `YadonyBusinessException.localized(HttpStatus, code, messageKey, args…)`, clés `problem.<code>.title/.detail` en FR **et** EN (apostrophe doublée `''`).
- Pas d'injection de service entre paquets : ports ou événements. Partagé dans `common/`, jamais de `Utils`.
- Aucun prix, montant, paiement, commission, remboursement, litige, versement ni ligne DAC7 pour un colis hors Yadony.
- Pas de code de retrait. Livraison = « J'ai livré » (voyageur, porteur, magasinier d'arrivée, société) ou réponse à la question bloquante.
- Question bloquante **24 h après l'arrivée**, relance **toutes les 24 h** tant que la réponse est « Pas encore » ; délais réglables (`yadony.external-parcels.delivery-question-delay`, défaut `PT24H`).
- Yadony n'envoie **aucun SMS** pour ces colis : le back fournit seulement les textes et liens à partager.
- Formulaire : photo, poids (kg, > 0), nature (catégories de contenu existantes), **nom et téléphone de l'expéditeur, nom et téléphone du destinataire, tous obligatoires** ; téléphones en E.164.
- Seulement les trajets **au kilo** (`availableKg` non nul) **non dédiés** (`linkedPackageRequestId` nul) ; trajets `KG_FREE` acceptés sans décompte ; au plus **50** colis hors Yadony par trajet.
- Le poids est retiré des kilos du trajet sous verrou pessimiste (`findByIdForUpdate`) et rendu à l'annulation ou au retour avant arrivée.
- Rattachement automatique : seulement les colis **non livrés de moins de 30 jours**, seulement sur un téléphone de confiance (SMS ou validé Yadony, jamais un numéro simplement déclaré). Saisie manuelle du numéro `DON-…` : rattache seulement si le téléphone de confiance correspond.
- Page publique : jamais de téléphone, de nom complet du voyageur, de montant ; prénom du destinataire seulement.
- Conservation : téléphones, noms et photo anonymisés **12 mois** après livraison, retour ou annulation.
- Couverture JaCoCo ≥ 90 % ; `./mvnw test` vert avant chaque commit ; pas de `mvnw` concurrent.
- Fiches assistant `assistant/kb/{fr,en}` mises à jour dans la même PR ; story `docs/stories-done/story-colis-hors-yadony-back.md` à la fin.

## Review Focus

- **Deux créations simultanées sur un trajet presque plein** : la seconde doit recevoir 422 avec les kilos restants, jamais faire passer `availableKg` sous zéro (test de concurrence dans la tâche 4).
- **Un trajet qui ne porte que des colis hors Yadony** : « Je suis arrivé » doit réussir et les faire passer `ARRIVED` (aujourd'hui `trip/no-parcel-departed`) (tâche 6).
- **Jeton de page inconnu, malformé ou d'un colis anonymisé** : 410 identique dans les trois cas, en-têtes `no-store`, `noindex`, `no-referrer` (tâche 7).
- **Numéro `DON-…` saisi par quelqu'un dont le téléphone ne correspond pas, ou avec seulement un numéro déclaré** : 403 `external-parcel-not-yours`, aucun rattachement, même message que pour un numéro inexistant pour ne pas révéler l'existence du colis (tâche 8).
- **Drapeau de la remise/livraison confirmées éteint mais drapeau des colis hors Yadony allumé** : `GET /me/pending-confirmations` doit quand même renvoyer les questions sur les colis hors Yadony (tâche 9).

---

### Task 1: Générateur partagé de numéros de suivi

**Files:**
- Create: `src/main/java/com/yadony/api/common/tracking/TrackingNumbers.java`, `common/tracking/TrackingNumberRegistry.java`
- Create: `src/main/java/com/yadony/api/matching/BidTrackingNumberRegistry.java`
- Modify: `matching/BidService.java:1507-1516` (déléguer), `payments/cash/CashCommissionService.java:83,1758` (supprimer la copie, déléguer), `matching/ThreadAcceptedBidListener.java:130`, `payments/.../MobileMoneyBidPaymentService.java:573`
- Test: `src/test/java/com/yadony/api/common/tracking/TrackingNumbersTest.java`

**Interfaces:**
- Produces: `public final class TrackingNumbers { public static String random(); }` (format `DON-` + 8 caractères de `ABCDEFGHJKMNPQRSTUVWXYZ23456789`, `SecureRandom`) ; `public interface TrackingNumberRegistry { boolean isTaken(String trackingNumber); }` ; `@Component TrackingNumberAllocator { String allocate(); }` dans `common/tracking/` qui tire `random()` jusqu'à ce qu'aucun `TrackingNumberRegistry` (tous les beans) ne le déclare pris, 5 essais puis `IllegalStateException`.
- `BidTrackingNumberRegistry` implémente `isTaken` par `bidRepository.existsByTrackingNumber`.

- [ ] **Step 1: Tests** `random_hasDonPrefixAndEightCharsFromAlphabet()` (regex `^DON-[ABCDEFGHJKMNPQRSTUVWXYZ23456789]{8}$`, 1 000 tirages), `allocate_retriesWhileARegistryReportsTaken()` (registre bouchon qui répond pris deux fois puis libre → 3 appels), `allocate_failsAfterFiveCollisions()`.
- [ ] **Step 2:** `./mvnw test -Dtest=TrackingNumbersTest` → FAIL (classe absente).
- [ ] **Step 3:** Implémenter ; remplacer les deux générateurs existants par `TrackingNumbers.random()` (comportement inchangé pour les bids : pas d'allocator côté bids dans ce lot).
- [ ] **Step 4:** `./mvnw test -Dtest='TrackingNumbersTest,BidServiceTest,CashCommissionServiceTest'` → PASS.
- [ ] **Step 5:** Commit `refactor(common): générateur partagé des numéros de suivi DON-`.

### Task 2: Schéma, entité et drapeau

**Files:**
- Create: `src/main/resources/db/migration/V421__external_parcels.sql`
- Create: `externalparcels/ExternalParcelEntity.java`, `ExternalParcelStatus.java`, `ExternalParcelEventEntity.java`, `ExternalParcelEventType.java`, `ExternalParcelRepository.java`, `ExternalParcelEventRepository.java`, `ExternalParcelsProperties.java`, `ExternalParcelTrackingNumberRegistry.java`
- Modify: `src/main/resources/application.yml` (bloc `yadony.external-parcels`), `application-test.yml` (activé, cron `-`)
- Test: `src/test/java/com/yadony/api/migrations/V421ExternalParcelsMigrationTest.java`

**Interfaces:**
- Produces: table `external_parcels` : `id uuid pk`, `announcement_id uuid not null fk announcements`, `created_by uuid not null fk users`, `tracking_number varchar(12) not null`, `public_token_enc text not null` (jeton chiffré, réutilisable pour repartager), `public_token_hash varchar(64) not null unique`, `photo_key varchar(500) not null`, `weight_kg numeric(6,2) not null check > 0`, `content_category varchar(40) not null`, `sender_name_enc text`, `sender_phone_enc text`, `sender_phone_key varchar(64)`, `recipient_name_enc text`, `recipient_phone_enc text`, `recipient_phone_key varchar(64)`, `sender_user_id uuid null`, `recipient_user_id uuid null`, `status varchar(24) not null check in (AT_DEPARTURE_STORE, WITH_TRAVELER, ARRIVED, DELIVERED, RETURNED, CANCELLED)`, `arrived_at`, `delivered_at`, `delivery_question_due_at`, `anonymized_at`, `created_at/updated_at/deleted_at` ; index unique partiel `uq_external_parcels_tracking_number (tracking_number) where deleted_at is null` ; index `(announcement_id)`, `(sender_phone_key)`, `(recipient_phone_key)`, `(delivery_question_due_at) where status = 'ARRIVED'`. Table `external_parcel_events` : `id`, `external_parcel_id fk`, `type varchar(24)` (CREATED, HANDED_TO_TRAVELER, ARRIVED, DELIVERED, RETURNED, CANCELLED), `actor_id`, `store_id null`, `occurred_at`.
- Colonnes `*_enc` : `EncryptedStringConverter` existant. `*_phone_key` : HMAC du numéro en chiffres seuls, même secret et même fonction que `ReceptionPhones.digitsKey` (via un port, tâche 8 ; ici seulement la colonne).
- `ExternalParcelsProperties` : record `@ConfigurationProperties("yadony.external-parcels")` : `boolean enabled` (défaut `false`, env `YADONY_EXTERNAL_PARCELS_ENABLED`), `int maxPerTrip` (50), `Duration deliveryQuestionDelay` (PT24H), `Duration retention` (P365D), `String publicBaseUrl` (défaut `https://yadony.com`), `String appDownloadUrl` (défaut `https://yadony.com/app`), `String cron` ; méthode `void requireEnabled()` → 404 `feature-disabled` (même clé que `DeclarationProperties`).
- `ExternalParcelTrackingNumberRegistry implements TrackingNumberRegistry`.

- [ ] **Step 1: Test de migration** (modèle `V419ReportsParcelIssueReasonsMigrationTest`, Flyway `target("421")`) : `zeroWeight_isRejectedByCheck()`, `unknownStatus_isRejectedByCheck()`, `duplicateLiveTrackingNumber_isRejected()`, `duplicateTrackingNumber_allowedWhenFirstSoftDeleted()`.
- [ ] **Step 2:** `./mvnw test -Dtest=V421ExternalParcelsMigrationTest` → FAIL.
- [ ] **Step 3:** Écrire V421, les entités (soft delete), les dépôts (`findByIdForUpdate`, `countByAnnouncementIdAndStatusNot(UUID, ExternalParcelStatus)`, `existsByAnnouncementIdAndStatusIn`, `findByPublicTokenHash`, `findByTrackingNumber`), le registre, le bloc de configuration.
- [ ] **Step 4:** Test de migration → PASS ; `./mvnw test -Dtest='*ContextLoads*'` → PASS.
- [ ] **Step 5:** Commit `feat(external-parcels): schéma V421, entités et drapeau`.

### Task 3: Ports des trajets et du téléphone

**Files:**
- Create: `externalparcels/port/TripPort.java` (interface), `matching/ExternalParcelTripAdapter.java` (implémentation)
- Create: `externalparcels/port/PhonePort.java` (interface), `matching/reception/ExternalParcelPhoneAdapter.java` (implémentation réutilisant `ReceptionPhones` et `PhoneLookupService`)
- Modify: `matching/TripCapacity.java` (surcharges par poids)
- Test: `src/test/java/com/yadony/api/matching/ExternalParcelTripAdapterTest.java`

**Interfaces:**
- Produces (dans `externalparcels/port/TripPort`) :
  - `TripView lockForExternalParcel(UUID announcementId)` : verrou `findByIdForUpdate`, renvoie `record TripView(UUID id, UUID creatorId, UUID carrierIdOrNull, String status, boolean perKg, boolean kgFree, boolean dedicated, UUID departureStoreId, UUID arrivalStoreId, String departureCity, String arrivalCity, LocalDateTime departureAt)`.
  - `void reserveKg(UUID announcementId, BigDecimal kg)` : `TripCapacity.assertWeightBookableExternal` puis `reserveCapacity`, sauvegarde ; 422 `weight-exceeds-capacity` avec propriété `remainingKg`.
  - `void releaseKg(UUID announcementId, BigDecimal kg)`.
  - `ScanRight assertCanAct(UUID announcementId, UUID userId, Side side)` délégué à `TrackingActorPolicy.assertCanScan(trip, user, side, "forbidden", "problem.forbidden.detail")` ; `enum Side { DEPARTURE, ARRIVAL }` ; `record ScanRight(UUID actorId, UUID storeIdOrNull, String kind)`.
- `interface PhonePort { Optional<String> toE164(String raw, String defaultCountryIso); String digitsKey(String e164); Optional<String> trustedPhoneOf(UUID userId); }` (`trustedPhoneOf` : numéro SMS Firebase, sinon numéro déclaré de niveau YADONY_VERIFIED ; jamais DECLARED).
- `TripCapacity` gagne `static void assertWeightBookableExternal(AnnouncementEntity, BigDecimal)` et réutilise `reserveCapacity` / `releaseCapacity` de l'entité (pas de bid).

- [ ] **Step 1: Tests** `reserveKg_decrementsAndSwitchesToFullAtZero()`, `reserveKg_overRemaining_throws422WithRemainingKg()`, `reserveKg_onKgFree_changesNothing()`, `releaseKg_restoresAndReopensFullTrip()`, `assertCanAct_departureStorekeeperOfOtherStore_throws403WrongStore()`, `toE164_normalizesLocalSenegalNumber()`, `trustedPhoneOf_declaredOnly_isEmpty()`.
- [ ] **Step 2:** `./mvnw test -Dtest=ExternalParcelTripAdapterTest` → FAIL.
- [ ] **Step 3:** Implémenter l'adaptateur (`@Component`, `@Transactional(propagation = MANDATORY)` pour `reserveKg`/`releaseKg` : l'appelant tient la transaction).
- [ ] **Step 4:** → PASS.
- [ ] **Step 5:** Commit `feat(external-parcels): port des trajets (kilos et droits)`.

### Task 4: Création et liste côté transport

**Files:**
- Create: `externalparcels/ExternalParcelService.java`, `ExternalParcelController.java`, `dto/CreateExternalParcelRequest.java`, `dto/ExternalParcelResponse.java`, `dto/ShareLinksResponse.java`, `ExternalParcelTokens.java`
- Modify: `common/media/MediaKeys.java:21` (préfixe `external_parcels/`), `common/media/MediaPurpose.java` (`EXTERNAL_PARCEL`), `common/StorageController.java` (`POST /storage/upload/external-parcel?announcementId=` → `{key, url}`, droits via `TripPort.assertCanAct(…, DEPARTURE)`), `i18n/messages_{fr,en}.properties`
- Test: `src/test/java/com/yadony/api/externalparcels/ExternalParcelControllerIntegrationTest.java`, `ExternalParcelCreationConcurrencyIT.java`

**Interfaces:**
- Consumes: `TripPort` (tâche 3), `TrackingNumberAllocator` (tâche 1), `AuditService.log(entityType, entityId, action, actorId, payload)`.
- Produces:
  - `POST /announcements/{id}/external-parcels` body `record CreateExternalParcelRequest(@NotBlank String photoKey, @NotNull @DecimalMin("0.1") BigDecimal weightKg, @NotBlank String contentCategory, @NotBlank @Size(max=80) String senderName, @NotBlank String senderPhone, @NotBlank @Size(max=80) String recipientName, @NotBlank String recipientPhone)` → 201 `ExternalParcelResponse`.
  - `GET /announcements/{id}/external-parcels` → `List<ExternalParcelResponse>` (créateur, porteur, magasiniers du trajet).
  - `GET /external-parcels/{id}/share` → `record ShareLinksResponse(String trackingUrl, String appUrl, String senderMessage, String recipientArrivalMessage, String senderPhone, String recipientPhone)` (textes localisés à la langue du demandeur ; `senderPhone`/`recipientPhone` pour `wa.me` et `sms:` côté app).
  - `record ExternalParcelResponse(UUID id, UUID announcementId, String trackingNumber, String status, BigDecimal weightKg, String contentCategory, String photoUrl, String senderName, String senderPhone, String recipientName, String recipientPhone, LocalDateTime createdAt, LocalDateTime arrivedAt, LocalDateTime deliveredAt)` (téléphones présents seulement pour l'équipe du trajet).
  - `ExternalParcelTokens` : `String newToken()` (32 octets `SecureRandom`, base64url sans remplissage), `String hash(String token)` (SHA-256 hex), modèle `InviteLinkService`.
- Règles : `requireEnabled()` ; trajet `ACTIVE`, `FULL` ou `IN_PROGRESS` non arrivé, `perKg`, non `dedicated` sinon 422 `external-parcel-trip-not-eligible` ; plus de `maxPerTrip` colis vivants → 422 `external-parcel-trip-limit` ; téléphones normalisés E.164 (`PhonePort.toE164`, puis `*_phone_key = PhonePort.digitsKey`) sinon 422 `invalid-phone` ; statut initial `WITH_TRAVELER` si l'acteur est créateur ou porteur, `AT_DEPARTURE_STORE` si magasinier ou société sur un trajet avec magasin de départ ; événement `CREATED` ; audit `EXTERNAL_PARCEL` / `CREATED` sans téléphones dans le payload.

- [ ] **Step 1: Tests** `create_byTripCreator_returns201WithDonNumberAndWithTravelerStatus()`, `create_decrementsTripAvailableKg()`, `create_withoutRecipientName_returns422()`, `create_onDedicatedTrip_returns422NotEligible()`, `create_onM3Trip_returns422NotEligible()`, `create_51stParcel_returns422TripLimit()`, `create_byStranger_returns403()`, `create_flagOff_returns404FeatureDisabled()`, `list_hidesPhonesFromNobodyOutsideTripTeam()`, `share_returnsLocalizedMessagesWithTrackingAndAppUrls()` ; concurrence : `twoCreationsOnLastKilos_onlyOneSucceeds_availableKgNeverNegative()` (deux threads, 3 kg restants, 2 × 2 kg).
- [ ] **Step 2:** → FAIL.
- [ ] **Step 3:** Implémenter service + contrôleur + upload photo + clés i18n (`problem.external-parcel-trip-not-eligible`, `problem.external-parcel-trip-limit`, `externalparcel.share.sender`, `externalparcel.share.recipient-arrival`).
- [ ] **Step 4:** → PASS.
- [ ] **Step 5:** Commit `feat(external-parcels): création, liste et liens de partage`.

### Task 5: Compteurs sur le trajet (carte « Colis », jauge, feuille)

**Files:**
- Create: `matching/port/ExternalParcelCounts.java` (interface dans `matching`), `externalparcels/ExternalParcelCountsAdapter.java`
- Modify: `matching/dto/AnnouncementDetailResponse.java` (+ `Integer externalParcelCount`, `BigDecimal externalParcelKg`, nuls si drapeau éteint), assemblage dans `AnnouncementService`
- Test: `src/test/java/com/yadony/api/matching/AnnouncementDetailExternalCountsIT.java`

**Interfaces:**
- Produces: `interface ExternalParcelCounts { Counts forTrip(UUID announcementId); record Counts(int count, BigDecimal kg) {} }` (colis non annulés et non retournés).

- [ ] **Step 1: Tests** `detail_ofOwner_includesExternalCountAndKg()`, `detail_flagOff_hasNullExternalFields()`, `detail_ofPublicVisitor_hasNullExternalFields()`.
- [ ] **Step 2:** → FAIL.
- [ ] **Step 3:** Implémenter (champs `@JsonInclude(NON_NULL)` ; seulement pour l'équipe du trajet).
- [ ] **Step 4:** → PASS.
- [ ] **Step 5:** Commit `feat(external-parcels): compteurs sur le détail du trajet`.

### Task 6: Étapes, lots et arrivée

**Files:**
- Modify: `externalparcels/ExternalParcelService.java`, `ExternalParcelController.java`
- Create: `externalparcels/TripArrivedListener.java`
- Modify: `matching/AnnouncementService.java:2612-2620` (assouplir `trip/no-active-parcel` et `trip/no-parcel-departed` quand le port `ExternalParcelCounts` signale des colis hors Yadony vivants), `tracking/HandoverBatchService` (`handover-to-carrier` passe aussi les colis hors Yadony `AT_DEPARTURE_STORE` via un événement `ExternalHandoverRequested`), `tracking/ArrivalBatchService` (publier `TripArrivedEvent` aussi sur le chemin magasin d'arrivée, `targets` vide), `cancellation/CancellationService.java:170` et `AnnouncementService.java:3052` (bloquer si colis hors Yadony vivants : `AT_DEPARTURE_STORE`, `WITH_TRAVELER`, `ARRIVED`)
- Test: `src/test/java/com/yadony/api/externalparcels/ExternalParcelStepsIntegrationTest.java`

**Interfaces:**
- Produces: `POST /external-parcels/{id}/handover` (→ `WITH_TRAVELER`), `/arrive` (→ `ARRIVED`, `arrived_at`, `delivery_question_due_at = arrived_at + deliveryQuestionDelay`), `/deliver` (« J'ai livré » → `DELIVERED`, `delivered_at`, efface `delivery_question_due_at`), `/return` (→ `RETURNED`, rend les kilos si pas encore arrivé), `/cancel` (seulement depuis `AT_DEPARTURE_STORE` ou `WITH_TRAVELER` avant départ du trajet → `CANCELLED`, rend les kilos) ; chaque étape : droits par `TripPort.assertCanAct` (côté départ pour handover/cancel, côté arrivée pour arrive/deliver/return), transition refusée → 409 `external-parcel-invalid-transition`, événement en table, audit, push aux comptes rattachés (tâche 8 fournit `sender_user_id`/`recipient_user_id`).
- `TripArrivedListener` : sur `TripArrivedEvent`, passe tous les colis hors Yadony `WITH_TRAVELER` du trajet en `ARRIVED` (même horodatage), idempotent.

- [ ] **Step 1: Tests** `deliver_fromArrived_setsDeliveredAndClearsQuestion()`, `deliver_fromWithTraveler_returns409()`, `arrive_setsQuestionDueAt24hLater()`, `markArrived_onTripWithOnlyExternalParcels_succeedsAndArrivesThem()`, `return_beforeArrival_releasesKg()`, `cancelTrip_withLiveExternalParcel_returns409TripHasParcels()`, `deleteDraft_withLiveExternalParcel_returns409()`, `arrivalStorekeeper_canDeliver_departureStorekeeper_cannot()`.
- [ ] **Step 2:** → FAIL.
- [ ] **Step 3:** Implémenter.
- [ ] **Step 4:** → PASS ; suites existantes `AnnouncementServiceTest`, `CancellationServiceTest`, `ArrivalBatchServiceTest` → PASS.
- [ ] **Step 5:** Commit `feat(external-parcels): étapes, arrivée du trajet et garde-fous d'annulation`.

### Task 7: Page publique `/c/{token}`

**Files:**
- Create: `externalparcels/ExternalParcelPageController.java`, `src/main/resources/templates/external/tracking.html`
- Modify: `config/SecurityConfig.java:165-239` (`"/c/*"`), `ratelimit/RateLimitRule.java` (`EXTERNAL_PARCEL_PAGE_IP(Key.IP, Set.of("GET"), List.of("/c/*"), 60, Duration.ofMinutes(10))`), `nginx/nginx.conf` et `nginx/nginx.staging.conf` (bloc `location ~ ^/c/([A-Za-z0-9_-]+)$` → `proxy_pass $backend/api/v1/c/$1`, dans les deux serveurs yadony.com et pro.yadony.com, **avant** la regex 404 `^/(api|tracking|annonce|demande|i)(/|$)` à laquelle on ajoute `c`), `i18n/messages_{fr,en}.properties`
- Test: `src/test/java/com/yadony/api/externalparcels/ExternalParcelPageControllerTest.java`

**Interfaces:**
- Produces: `GET /c/{token}` → vue `external/tracking` (modèle : `templates/recipient/tracking.html` pour le style, `InviteLinkPageController` pour les en-têtes) ; contenu : badge « Hors Yadony », statut, trajet (villes, date), étapes avec heures, lieu de retrait (magasin d'arrivée s'il existe, sinon « comme convenu avec le voyageur »), photo (URL signée 1 h), prénom du destinataire, boutons « Ouvrir dans Yadony » et « Télécharger l'app ». Jeton inconnu, malformé, colis supprimé ou anonymisé → 410 page générique identique.

- [ ] **Step 1: Tests** `page_validToken_rendersStatusStepsAndNoPhone()` (le HTML ne contient ni `+33` ni `+221` ni le nom complet du voyageur), `page_unknownToken_returns410()`, `page_malformedToken_returns410SameBody()`, `page_anonymizedParcel_returns410()`, `page_setsNoStoreNoIndexNoReferrerHeaders()`, `page_flagOff_returns404()`.
- [ ] **Step 2:** → FAIL.
- [ ] **Step 3:** Implémenter (recherche par `hash(token)`).
- [ ] **Step 4:** → PASS ; `nginx -t` sur les deux fichiers via `docker run --rm -v $PWD/nginx:/etc/nginx:ro nginx:1.27 nginx -t -c /etc/nginx/nginx.conf` → `syntax is ok`.
- [ ] **Step 5:** Commit `feat(external-parcels): page publique de suivi /c/{token}`.

### Task 8: Rattachement aux comptes

**Files:**
- Create: `externalparcels/ExternalParcelLinker.java`, `externalparcels/ExternalParcelCatchUpListener.java`, `externalparcels/MyExternalParcelsController.java`, `dto/MyExternalParcelResponse.java`
- Test: `src/test/java/com/yadony/api/externalparcels/ExternalParcelLinkingIT.java`

**Interfaces:**
- Produces:
  - `ExternalParcelLinker.catchUp(UUID userId)` (`REQUIRES_NEW`) : rattache comme expéditeur ou destinataire les colis non `DELIVERED`/`RETURNED`/`CANCELLED`, créés il y a moins de 30 jours, dont `sender_phone_key` / `recipient_phone_key` = `digitsKey(trustedPhone)` et dont le côté n'est pas déjà rattaché.
  - `ExternalParcelCatchUpListener` : copie de `ReceptionCatchUpListener` (`@Async`, `@TransactionalEventListener(AFTER_COMMIT, fallbackExecution = true)` sur `UserRegisteredEvent` et `UserPhoneAttachedEvent`, try/catch journalisé).
  - `POST /me/external-parcels/claim` `{trackingNumber}` → 200 `MyExternalParcelResponse` ou 403 `external-parcel-not-yours` (même réponse si le numéro n'existe pas).
  - `GET /me/external-parcels` → `List<MyExternalParcelResponse>` : `record MyExternalParcelResponse(UUID id, String trackingNumber, String role /* SENDER|RECIPIENT */, String status, String departureCity, String arrivalCity, LocalDateTime departureAt, BigDecimal weightKg, String contentCategory, String photoUrl, String counterpartFirstName, String travelerFirstName, String trackingUrl, List<StepDto> steps)` ; aucun téléphone, aucun montant.

- [ ] **Step 1: Tests** `registration_withMatchingSmsPhone_linksSenderSide()`, `registration_withOnlyDeclaredPhone_linksNothing()`, `catchUp_ignoresParcelsOlderThan30Days()`, `claim_withMatchingPhone_links()`, `claim_wrongPhone_returns403NotYours()`, `claim_unknownNumber_returnsSame403()`, `mine_neverExposesPhones()`.
- [ ] **Step 2:** → FAIL.
- [ ] **Step 3:** Implémenter (consomme `PhonePort` de la tâche 3).
- [ ] **Step 4:** → PASS.
- [ ] **Step 5:** Commit `feat(external-parcels): rattachement par téléphone de confiance et « Ajouter à mes colis »`.

### Task 9: Question bloquante et relances

**Files:**
- Create: `externalparcels/ExternalDeliveryQuestionScheduler.java`, `externalparcels/port/PendingExternalQuestions.java` (interface dans `tracking/declaration/`, implémentée dans `externalparcels/`)
- Modify: `tracking/declaration/PendingConfirmationsService.java:161` (fusionner les questions hors Yadony ; ne plus exiger le drapeau des déclarations pour elles), `tracking/declaration/dto/PendingConfirmationDto.java` (+ `UUID externalParcelId`, `@JsonInclude(NON_NULL)`), `notifications/NotificationTexts.java`, `notifications/NotificationDeeplink.java:29` (type `EXTERNAL_DELIVERY_QUESTION` → `traveler/{announcementId}`), `notifications/NotificationTypes.java`, `ExternalParcelController` (`POST /external-parcels/{id}/delivery-answer`)
- Test: `src/test/java/com/yadony/api/externalparcels/ExternalDeliveryQuestionIT.java`

**Interfaces:**
- Produces: `kind = "ASK_EXTERNAL_DELIVERY"` dans `GET /me/pending-confirmations` pour l'auteur à interroger (créateur, sinon porteur) quand `status = ARRIVED` et `delivery_question_due_at <= now` ; `POST /external-parcels/{id}/delivery-answer` `{answer: DELIVERED|NOT_YET|RETURNED}` : `DELIVERED` → comme `/deliver`, `RETURNED` → comme `/return`, `NOT_YET` → `delivery_question_due_at = now + deliveryQuestionDelay` ; scheduler (cron `yadony.external-parcels.cron`, défaut toutes les 15 min) : pour chaque colis dû non encore notifié depuis la dernière échéance, push `EXTERNAL_DELIVERY_QUESTION` (texte « Avez-vous livré le colis de {expéditeur} ? »), idempotent.

- [ ] **Step 1: Tests** `pending_listsExternalQuestionAfter24h_notBefore()`, `pending_flagDeclarationsOff_stillListsExternalQuestions()`, `answerNotYet_postponesBy24h()`, `answerDelivered_closesQuestion()`, `scheduler_sendsOnePushPerDueParcel_idempotent()`.
- [ ] **Step 2:** → FAIL.
- [ ] **Step 3:** Implémenter.
- [ ] **Step 4:** → PASS ; `PendingConfirmationsServiceTest` → PASS.
- [ ] **Step 5:** Commit `feat(external-parcels): question bloquante 24 h après l'arrivée et relances`.

### Task 10: Anonymisation, fiches assistant, story, couverture

**Files:**
- Create: `externalparcels/ExternalParcelRetentionJob.java`, `src/main/resources/assistant/kb/fr/colis-hors-yadony.md`, `assistant/kb/en/colis-hors-yadony.md`, `docs/stories-done/story-colis-hors-yadony-back.md`
- Test: `src/test/java/com/yadony/api/externalparcels/ExternalParcelRetentionJobTest.java`

**Interfaces:**
- Produces: job quotidien : colis `DELIVERED`, `RETURNED` ou `CANCELLED` depuis plus de `retention` → `sender_*`, `recipient_*` à nul, photo supprimée du stockage, `anonymized_at` posé, audit `ANONYMIZED` ; la page `/c/` répond alors 410. Fiche assistant (même `id` FR/EN, routes `/trips/:id` déjà en liste blanche — vérifier `KnowledgeBase.routeWhitelist`).

- [ ] **Step 1: Tests** `retention_anonymizesAfter365Days_keepsTrackingNumberAndEvents()`, `retention_leavesRecentParcelsUntouched()`.
- [ ] **Step 2:** → FAIL.
- [ ] **Step 3:** Implémenter ; écrire fiches et story.
- [ ] **Step 4:** `./mvnw test jacoco:report` → tous verts, couverture globale ≥ 90 % (relever le chiffre dans la story).
- [ ] **Step 5:** Commit `feat(external-parcels): anonymisation à 12 mois, fiches assistant et story`.

---

**Hors lot 1 (lots suivants, ne pas faire ici) :** écrans de l'app (lot 2), Yadony Pro web et comptoir (lot 3), essai de l'abonnement (lot 4). PR back à ouvrir avant les PR clientes ; drapeau éteint en production.
