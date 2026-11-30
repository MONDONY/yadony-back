# Magasins et magasiniers — Plan d'implémentation (BACK)

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Une société crée ses magasins, place des magasiniers (membres de son équipe) qui reçoivent et livrent les colis, et rattache un magasin au départ et/ou à l'arrivée de ses trajets ; le voyageur ne fait que transporter.

**Architecture:** Le magasin est une table du paquet `company/` ; le magasinier est un lien `company_members` de rôle `STOREKEEPER` avec un `store_id`. Le trajet gagne deux magasins facultatifs dont l'adresse est copiée dans `pickup_*`/`delivery_*`. Le suivi réutilise DEPART (passage 1), TRANSIT (passage 2), `confirm-delivery` (passage 4) et ajoute un seul type, `STORE_ARRIVAL` (passage 3). `TrackingActors` devient un composant qui raisonne par côté (départ, arrivée) et qui sépare lire de scanner. Tout est derrière `yadony.company.stores.enabled` (faux).

**Tech Stack:** Spring Boot 3.4 / Java 21, PostgreSQL 16 + Flyway, JUnit 5 + Mockito + MockMvc, `YadonyBusinessException.localized`, `AuditService`, `NotificationDispatcher`.

**Spec:** `docs/superpowers/specs/2026-11-29-magasins-magasiniers-design.md` (à lire en entier avant la tâche 1, y compris « Points tranchés après la relecture »).

**Périmètre :** BACK seulement (lots Back 1 à 3 de la spec). Plans séparés après : APP (Flutter), ADMIN (Nuxt). Branche `feature/magasins-magasiniers`, partie de `feature/societe-porteurs` (PR #805, **non fusionnée** : ne rien fusionner, consigne du propriétaire).

## Global Constraints

- Créateur du trajet = société = bénéficiaire du paiement. `DeliveryConfirmedEvent` garde le créateur. Ni le voyageur ni le magasinier ne touchent d'argent.
- Mot affiché : **Magasinier** / magasinière. Code : `STOREKEEPER`. Rôle voyageur : `TRAVELER`.
- Magasin : `name` ≤ 80, `address_label` ≤ 500, `lat`/`lng` DECIMAL(9,6) obligatoires, `country` ISO-2, `timezone` IANA, `phone_e164` facultatif **jamais dans un DTO public ni dans un journal/audit/erreur**, horaires = 7 jours × au plus **3 plages** `{"open":"HH:mm","close":"HH:mm"}`, ouverture < fermeture, sans chevauchement, liste vide = fermé. Statuts `ACTIVE`, `ARCHIVED`.
- Limites : **20 magasins actifs** par société, **20 liens d'invitation actifs** par société, lien valable **7 jours**, usage unique.
- Magasinier : lien `ACCEPTED`, rôle `STOREKEEPER`, **KYC VERIFIED vérifié à chaque geste**. Un membre retiré ou parti perd ses droits immédiatement. Un seul magasin par magasinier et par société ; une personne peut avoir un lien TRAVELER et un lien STOREKEEPER dans la même société.
- Côté départ (passages 1 et 2) : créateur, porteur ou magasinier du `departure_store_id`. Côté arrivée (passages 3 et 4) : créateur, porteur ou magasinier du `arrival_store_id`. Sinon 403 `wrong-store` pour un magasinier.
- Code destinataire inchangé : **3 essais** puis code bloqué (`TrackingService.MAX_CODE_ATTEMPTS`).
- `offlineTimestamp` accepté pour DEPART, TRANSIT et STORE_ARRIVAL, rejeté s'il dépasse l'heure serveur de plus de 5 min (règle existante). Jamais pour `confirm-delivery`.
- Porteur et magasinier lisent **sans montant ni téléphone**, personnes en **prénom + initiale** seulement.
- Anciens clients : le champ `eventType` d'une étape renvoie `TRANSIT` pour `STORE_ARRIVAL` ; nouveau champ `step` = vrai type.
- Drapeau éteint : endpoints magasins, liens et listes du magasin en **404**, champs magasin absents (null) des réponses, `TrackingActors` se comporte comme aujourd'hui. `actor_id`/`store_id` des scans se remplissent quand même.
- Règles du dépôt : migrations Flyway V(n+1) seulement (**V408 est le prochain numéro sur cette branche** ; avant la PR, revérifier le dernier numéro sur `origin/main` et sur #805, et renuméroter si collision), soft delete, RFC 7807 via `YadonyBusinessException.localized(HttpStatus, code, messageKey, args...)` avec clés dans les deux bundles de messages, `audit_log` pour toute action significative, paquets couplés par événements (lecture d'un repository d'un autre paquet tolérée, comme `CompanyPolicy`), fiches assistant FR+EN dans la même PR.
- Aucun `Co-Authored-By`, jamais de commit sur `main`, pas de `-DskipTests`, couverture ≥ 90 %, un seul `mvnw` à la fois (`./mvnw test -Dtest=<Classe>` par tâche, suite complète avant la PR).

## Review Focus

Chaque ligne a son test dans la tâche indiquée.

1. Un trajet **sans magasin** se comporte exactement comme avant : DEPART par le voyageur, TRANSIT répétable, `mark-arrived`, livraison (T5, T6).
2. Un magasinier d'un **autre magasin** de la même société, ou d'une autre société, ne peut ni scanner ni lire un colis (403 `wrong-store`), y compris en rejeu hors ligne (T4).
3. Horaires : magasin d'Abidjan (UTC+0) consulté à 23h30 heure de Paris ; plage qui finit à minuit ; dimanche fermé ; `nextChange` correct le samedi soir (T1).
4. Lien d'invitation : deux acceptations simultanées du même lien → une seule réussit ; lien expiré, utilisé ou révoqué → même réponse, sans fuite d'information (T8).
5. Archivage d'un magasin utilisé par un trajet non terminé → 409, et l'archivage détache ses magasiniers sans toucher aux voyageurs (T1, T2).

---

## File Structure

- Create `company/` : `StoreEntity`, `StoreStatus`, `StoreRepository`, `StoreHours` (valeur + calcul ouvert/fermé), `StoreService`, `StoreController`, `CompanyMemberRole`, `InviteLinkEntity`, `InviteLinkRepository`, `InviteLinkService`, `InviteLinkController`, `InviteLinkPageController` (page HTML publique), `StoreParcelQuery`, `StoreParcelController`, `dto/{StoreRequest,StoreResponse,StoreView,PublicStoreView,InviteLinkResponse,InviteLinkPreview,StoreParcelResponse,MembershipResponse}`, `events/{StoreArchivedEvent}`.
- Create `tracking/TrackingActorPolicy` (remplace la classe statique `TrackingActors`), `tracking/TrackingSide`, `tracking/HandoverBatchService`, `tracking/events/StoreArrivalRecordedEvent`, `matching/StoreArrivalTripListener`.
- Modify `company/CompanyMemberEntity|Service|Controller|CarrierAssignmentService|CompanyProperties`, `tracking/TrackingService|TrackingController|TrackingEventEntity|TrackingEventType|ParcelSteps|PickupCodeRequestService|dto/TrackingEventResponse|dto/QrScanRequest`, `common/StorageController`, `matching/AnnouncementEntity|AnnouncementService|AnnouncementController` + DTO de création/détail, `auth/dto/ProfilePublicResponse` + `ProfilePublicController`, `signalements/` (motifs), bundles de messages.
- Create `assistant/kb/{fr,en}/magasins-magasiniers.md` ; modify `societe-voyageurs.md`, fiche du suivi.
- Tests : miroir sous `src/test/java/com/yadony/api/`.

---

### Task 0: Drapeau et réglages

**Files:**
- Modify: `company/CompanyProperties.java`, `src/main/resources/application.yml`, `src/test/resources/application-test.yml`
- Test: `company/SocieteFlagsPropertiesTest.java`

**Interfaces:**
- Produces: `CompanyProperties#storesEnabled(): boolean` (`yadony.company.stores.enabled`, défaut false), `#maxActiveStores()` (20), `#maxActiveInviteLinks()` (20), `#inviteLinkTtlDays()` (7). `CompanyProperties.defaults(boolean carrierUi, boolean stores)` ; garder l'ancienne `defaults(boolean)` (stores = false).

- [ ] **Step 1: Test** `SocieteFlagsPropertiesTest` : `stores_flag_defaults_to_false`, `store_limits_default_to_20_20_7`, `test_profile_turns_stores_on`.
- [ ] **Step 2: Run** `./mvnw test -Dtest=SocieteFlagsPropertiesTest` → FAIL.
- [ ] **Step 3: Implémenter** le sous-record `Stores(@DefaultValue("false") boolean enabled, @DefaultValue("20") int maxActive)` et `InviteLinks(@DefaultValue("20") int maxActive, @DefaultValue("7") int ttlDays)` ; `application-test.yml` : `yadony.company.stores.enabled: true`.
- [ ] **Step 4: Run** → PASS, puis `./mvnw test -Dtest='Carrier*,CompanyMember*'` (aucune régression).
- [ ] **Step 5: Commit** `chore(company): drapeau et limites des magasins`.

---

### Task 1: Magasins (table, horaires, CRUD)

**Files:**
- Create: `V408__company_stores.sql`, `company/StoreEntity`, `StoreStatus`, `StoreRepository`, `StoreHours`, `StoreService`, `StoreController`, `dto/StoreRequest`, `dto/StoreResponse`, `events/StoreArchivedEvent`
- Test: `company/StoreHoursTest`, `company/StoreServiceTest`, `company/StoreControllerIntegrationTest`

**Interfaces:**
- Consumes: `CompanyPolicy#isCompany(UUID)`, `CompanyProperties`, `AuditService#log`.
- Produces:
  - Table `company_stores` (colonnes de la spec §1, `opening_hours jsonb NOT NULL`, `status varchar(20)`, BaseEntity, index `(company_id) WHERE deleted_at IS NULL AND status='ACTIVE'`).
  - `StoreHours.parse(JsonNode): StoreHours` (lève 422 `store-hours-invalid`) ; `StoreHours#openAt(ZonedDateTime): boolean` ; `StoreHours#nextChange(ZonedDateTime): Optional<StoreHours.Change>` avec `record Change(boolean opens, DayOfWeek day, LocalTime at)`.
  - `StoreService#create(UUID companyId, StoreRequest): StoreResponse`, `#update(UUID companyId, UUID storeId, StoreRequest)`, `#archive(UUID companyId, UUID storeId)`, `#listForCompany(UUID companyId): List<StoreResponse>`, `#findActiveOwned(UUID companyId, UUID storeId): StoreEntity` (404 `store-not-found` sinon), `#view(StoreEntity, Instant now, boolean withPhone): StoreView`.
  - `StoreView(UUID id, String name, String addressLabel, String city, String country, BigDecimal lat, BigDecimal lng, String timezone, JsonNode openingHours, boolean openNow, String nextChangeLabel, String phoneE164 /* null si !withPhone */)`.
  - Endpoints (`hasAnyRole('SENDER','TRAVELER')`, 404 si drapeau éteint) : `GET /company/stores`, `POST /company/stores` (201), `PUT /company/stores/{id}`, `POST /company/stores/{id}/archive` (204).
  - Événement `StoreArchivedEvent(UUID companyId, UUID storeId)`.
- Erreurs : 403 `company-required` ; 422 `store-hours-invalid`, `store-phone-invalid` ; 409 `store-limit-reached`, `store-in-use`.

- [ ] **Step 1: Tests** `StoreHoursTest` : `closed_day_is_closed`, `open_inside_range`, `closed_at_exact_close_time`, `range_ending_at_midnight_is_open_at_2359`, `abidjan_store_open_when_paris_is_one_hour_ahead` (fuseau du magasin, pas du serveur), `next_change_saturday_evening_is_monday_9h_when_sunday_closed`, `rejects_overlap`, `rejects_four_ranges`, `rejects_open_after_close`, `rejects_bad_time_format`. `StoreServiceTest` : `non_company_cannot_create_403`, `create_ok_and_audited_without_phone_in_audit`, `twenty_first_active_store_is_409`, `update_other_company_store_is_404`, `archive_store_used_by_unfinished_trip_is_409_store-in-use`, `archive_free_store_publishes_StoreArchivedEvent`, `view_hides_phone_when_not_requested`. Contrôleur : 401 sans jeton, 404 drapeau éteint, 201 création, 422 horaires faux en `application/problem+json`.
- [ ] **Step 2: Run** `./mvnw test -Dtest='StoreHoursTest,StoreServiceTest,StoreControllerIntegrationTest'` → FAIL.
- [ ] **Step 3: Implémenter.** « Trajet non terminé » = `announcements` avec `departure_store_id` ou `arrival_store_id` = le magasin et statut hors `COMPLETED, CANCELLED, REMOVED_BY_ADMIN` (requête dans `StoreRepository` en SQL natif, la colonne arrive en T3 : écrire ce test d'archivage en T3 si la colonne manque, et le noter dans le rapport). Libellé `nextChangeLabel` en FR/EN via les bundles (« jusqu'à 19h », « ouvre lundi, 9h »). Audit `STORE_CREATED|STORE_UPDATED|STORE_ARCHIVED`.
- [ ] **Step 4: Run** → PASS (migration sur base vide).
- [ ] **Step 5: Commit** `feat(company): magasins avec horaires et ouvert/fermé`.

---

### Task 2: Rôle et magasin sur l'équipe

**Files:**
- Create: `V409__company_member_role.sql`, `company/CompanyMemberRole`, `dto/MembershipResponse`
- Modify: `CompanyMemberEntity` (`role`, `storeId`), `CompanyMemberStatus` (+ `PENDING_CONFIRMATION`), `CompanyMemberRepository`, `CompanyMemberService`, `CompanyMemberController`, `dto/InviteRequest`, `dto/CompanyMemberResponse`, `CarrierAssignmentService` (porteur = lien TRAVELER)
- Test: `CompanyMemberServiceTest`, `CompanyMemberControllerIntegrationTest`, `CarrierAssignmentServiceTest`

**Interfaces:**
- Consumes: `StoreService#findActiveOwned` (T1), `StoreArchivedEvent` (T1).
- Produces:
  - Migration : `role varchar(20) NOT NULL DEFAULT 'TRAVELER'`, `store_id uuid NULL REFERENCES company_stores(id)`, CHECK `(role='STOREKEEPER') = (store_id IS NOT NULL)`, statut `PENDING_CONFIRMATION` autorisé, index vivant remplacé par `(company_id, member_id, role) WHERE deleted_at IS NULL AND status IN ('INVITED','PENDING_CONFIRMATION','ACCEPTED')`.
  - `CompanyMemberService#invite(UUID companyId, String username, CompanyMemberRole role, UUID storeIdOrNull)` (garder `invite(UUID, String)` = TRAVELER pour ne pas casser les appelants) ; `#changeStore(UUID companyId, UUID linkId, UUID storeId)` ; `#confirm(UUID companyId, UUID linkId)` et `#reject(UUID companyId, UUID linkId)` (PENDING_CONFIRMATION → ACCEPTED / REFUSED) ; `#isAcceptedMember(UUID companyId, UUID memberId, CompanyMemberRole role)` ; `#acceptedStorekeeperStoreIds(UUID memberId): Set<UUID>` (liens ACCEPTED STOREKEEPER, magasins ACTIVE) ; `#membershipsOf(UUID memberId): List<MembershipResponse>` (société, rôle, magasin).
  - Endpoints : `POST /company/members` `{username, role?, storeId?}` ; `PUT /company/members/{linkId}/store` `{storeId}` ; `POST /company/members/{linkId}/confirm|reject` ; `GET /me/memberships`. Tout `CompanyMemberController` passe à `hasAnyRole('SENDER','TRAVELER')`.
  - Listener `StoreArchivedEvent` (AFTER_COMMIT) : liens STOREKEEPER du magasin → `REMOVED`, notification au membre, audit.
- Erreurs : 422 `store-required-for-storekeeper`, `store-not-allowed-for-traveler` ; 404 `store-not-found` ; 409 `company-member-exists` (même personne, même rôle).

- [ ] **Step 1: Tests** : `invite_storekeeper_requires_store_422`, `invite_traveler_with_store_is_422`, `invite_storekeeper_of_other_company_store_is_404`, `same_person_can_be_traveler_and_storekeeper`, `same_person_same_role_twice_is_409`, `change_store_audited_and_other_company_404`, `confirm_moves_pending_to_accepted_and_notifies_member`, `reject_moves_pending_to_refused`, `confirm_non_pending_is_409`, `store_archived_removes_its_storekeepers_only`, `carrier_must_be_traveler_link` (un STOREKEEPER seul → `carrier-not-member`), `memberships_of_lists_role_and_store`, `existing_links_default_to_traveler` (migration). Contrôleur : un compte SENDER seul peut lister ses invitations et accepter.
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implémenter.** Le KYC n'est pas exigé pour accepter par pseudo (spec §2). Audit `COMPANY_MEMBER_STORE_CHANGED|COMPANY_MEMBER_CONFIRMED|COMPANY_MEMBER_REJECTED`.
- [ ] **Step 4: Run** → PASS, puis `./mvnw test -Dtest='Carrier*,CompanyMember*,WeeklyTripCap*'`.
- [ ] **Step 5: Commit** `feat(company): rôle voyageur ou magasinier, avec son magasin`.

---

### Task 3: Magasins sur le trajet, profil public, fiche colis

**Files:**
- Create: `V410__announcement_stores.sql`, `company/dto/PublicStoreView`
- Modify: `matching/AnnouncementEntity` (`departureStoreId`, `arrivalStoreId`), requête de création et de modification d'annonce + `AnnouncementService` (validation, copie d'adresse, verrou), DTO de détail d'annonce et de fiche colis expéditeur, `auth/dto/ProfilePublicResponse` + `ProfilePublicController`
- Test: `matching/AnnouncementStoresTest` (unit), `matching/AnnouncementStoresIntegrationTest`, `auth/ProfilePublicStoresIntegrationTest`

**Interfaces:**
- Consumes: `StoreRepository`, `StoreService#view`, `CompanyPolicy#isCompany`.
- Produces:
  - Colonnes `departure_store_id`, `arrival_store_id` (`uuid NULL REFERENCES company_stores(id)`), index partiels.
  - Requête de création/modification : `departureStoreId?`, `arrivalStoreId?`. Choisir un magasin copie `addressLabel`, `lat`, `lng` dans `pickup_*` (départ) ou `delivery_*` (arrivée) et ignore l'adresse envoyée pour ce côté.
  - Détail d'annonce : `departureStore: StoreView?`, `arrivalStore: StoreView?` (téléphone **null**).
  - Fiche colis expéditeur (même DTO que la rubrique Lieux) : `departureStore`/`arrivalStore` **avec** téléphone, seulement pour l'expéditeur du colis.
  - Profil public : `stores: List<PublicStoreView>` (magasins ACTIVE, sans téléphone), vide si pas société ou drapeau éteint.
- Erreurs : 403 `stores-company-only` ; 404 `store-not-found` (magasin d'une autre société ou archivé) ; 409 `departure-store-locked` (après un DEPART sur le trajet), `arrival-store-locked` (après un STORE_ARRIVAL ou une livraison).

- [ ] **Step 1: Tests** : `non_company_trip_with_store_is_403`, `store_of_other_company_is_404`, `archived_store_is_404`, `departure_store_copies_address_and_coords`, `arrival_only_keeps_free_pickup_address`, `later_store_address_change_does_not_change_trip_address`, `detail_shows_store_hours_and_openNow_without_phone`, `sender_parcel_sheet_shows_store_phone`, `other_user_parcel_sheet_404_or_no_phone`, `change_departure_store_after_depart_is_409`, `flag_off_hides_store_fields_and_rejects_store_ids_silently` (ignorés, adresse libre exigée), `public_profile_lists_active_stores_without_phone`. Puis le test d'archivage `store-in-use` de T1 s'il a été reporté.
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implémenter.** Le verrou du départ réutilise `AnnouncementRepository#countRemittedBids`. Audit `TRIP_STORES_CHANGED`.
- [ ] **Step 4: Run** → PASS, puis `./mvnw test -Dtest='Announcement*'`.
- [ ] **Step 5: Commit** `feat(matching): magasin de départ et d'arrivée sur un trajet de société`.

---

### Task 4: Droits par côté, auteur et magasin de chaque scan

**Files:**
- Create: `tracking/TrackingActorPolicy`, `tracking/TrackingSide`, `V411__tracking_event_actor_store.sql`
- Delete: `tracking/TrackingActors.java` (et son test, remplacé)
- Modify: `TrackingService` (l.165-176, 227, 570, 592 et tous les scans), `PickupCodeRequestService` (l.103), `common/StorageController` (l.60), `TrackingController` + `PickupCodeRequestController` (rôles), `TrackingEventEntity` (`actorId`, `storeId`), DTO de lecture (masquage)
- Test: `tracking/TrackingActorPolicyTest`, `tracking/TrackingStorekeeperIT`, `tracking/TrackingReadMaskTest`

**Interfaces:**
- Consumes: `CompanyMemberService#acceptedStorekeeperStoreIds` (T2) via `CompanyMemberRepository` + `StoreRepository` (lecture de repository, comme `CompanyPolicy`), `CompanyProperties#storesEnabled`.
- Produces:
  - `enum TrackingSide { DEPARTURE, ARRIVAL }` ; `TrackingSide.of(TrackingEventType)` : DEPART, TRANSIT → DEPARTURE ; STORE_ARRIVAL, ARRIVEE → ARRIVAL.
  - `TrackingActorPolicy` (`@Component`) : `boolean canScan(AnnouncementEntity, UserEntity, TrackingSide)` ; `ScanActor assertCanScan(AnnouncementEntity, UserEntity, TrackingSide, String forbiddenCode, String forbiddenKey)` avec `record ScanActor(UUID actorId, UUID storeIdOrNull, ActorKind kind)` et `enum ActorKind { CREATOR, CARRIER, STOREKEEPER }` ; `ReadAccess readAccess(AnnouncementEntity, UserEntity)` avec `enum ReadAccess { FULL /* créateur */, MASKED /* porteur, magasinier d'un des deux magasins */, NONE }`.
  - KYC VERIFIED exigé pour CARRIER non créateur (`carrier-kyc-required`, existant) et STOREKEEPER (`storekeeper-kyc-required`). Magasinier du mauvais magasin → 403 `wrong-store` avec en propriétés le nom du magasin attendu (pas son id interne).
  - Tous les nouveaux `tracking_events` ont `actor_id` ; `store_id` = magasin du magasinier, sinon le magasin du côté s'il existe, sinon null.
  - Lecture `MASKED` : pas de montant, pas de téléphone, `senderName`/`recipientName` réduits à prénom + initiale (fonction commune existante de masquage si elle existe dans `tracking/RecipientController` ; sinon `PersonNames.firstNameInitial(String)` dans `common/`).
  - `@PreAuthorize` des scans, `confirm-delivery`, `request-code`, lecture d'événements : `hasAnyRole('SENDER','TRAVELER')`.
- Erreurs : 403 `wrong-store`, `storekeeper-kyc-required`.

- [ ] **Step 1: Tests** `TrackingActorPolicyTest` : `creator_scans_both_sides`, `carrier_scans_both_sides_kyc_required`, `departure_storekeeper_scans_departure_only`, `arrival_storekeeper_scans_arrival_only`, `storekeeper_of_other_store_same_company_is_wrong-store`, `storekeeper_of_other_company_is_wrong-store`, `removed_storekeeper_loses_rights_immediately`, `storekeeper_without_verified_kyc_is_403`, `flag_off_storekeeper_has_no_rights`, `trip_without_stores_behaves_as_before`, `read_access_full_for_creator_masked_for_carrier_and_storekeeper_none_for_stranger`. `TrackingStorekeeperIT` (MockMvc, base réelle) : `storekeeper_with_sender_role_only_can_scan_depart`, `scan_records_actor_and_store`, `offline_replay_by_wrong_store_is_403_and_nothing_written`. `TrackingReadMaskTest` : `carrier_read_has_no_amount_no_phone_initials_only` (corrige le comportement #805), `creator_read_unchanged`.
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implémenter** et remplacer les quatre appelants. `StorageController` (upload de photo) prend le côté depuis le type d'étape demandé, DEPARTURE par défaut.
- [ ] **Step 4: Run** → PASS, puis `./mvnw test -Dtest='Tracking*,PickupCode*,ParcelScan*,DepartScan*'`.
- [ ] **Step 5: Commit** `feat(tracking): droits par côté pour le magasinier, auteur et magasin de chaque scan`.

---

### Task 5: Passages 1 et 2 (départ au magasin, remise au voyageur)

**Files:**
- Create: `tracking/HandoverBatchService`
- Modify: `TrackingService#recordScan` (TRANSIT idempotent si magasin de départ), `TrackingController` (endpoint lot), `ParcelSteps` (libellés), `dto/TrackingEventResponse` (`step`, `stepLabel`), `company/CarrierAssignmentService` (gel)
- Test: `tracking/StorePassagesIT`, `tracking/ParcelStepsTest`, `company/CarrierAssignmentServiceTest`

**Interfaces:**
- Consumes: `TrackingActorPolicy` (T4), `departureStoreId` (T3).
- Produces:
  - `POST /tracking/announcements/{id}/handover-to-carrier` → `{handedOver: int, alreadyDone: int}` : un TRANSIT par colis HANDED_OVER du trajet, droit côté DEPARTURE ; accepte `offlineTimestamp`. Le voyageur porteur « J'ai pris les colis » appelle le même endpoint.
  - Sur un trajet **avec** magasin de départ : un TRANSIT d'un colis déjà IN_TRANSIT répond 200 avec l'étape existante, sans ligne nouvelle. Sans magasin de départ : inchangé.
  - Libellés : DEPART par un magasinier ou sur trajet avec magasin de départ → « Au magasin de {nom} » / « At {name} store » ; TRANSIT sur ce trajet → « En route ». `TrackingEventResponse` gagne `step` (nom réel du type) et `stepLabel`.
  - Gel du porteur : avec magasin de départ, `carrier-locked-parcel-remitted` se déclenche au premier **TRANSIT** (ou départ du trajet) au lieu du premier DEPART.

- [ ] **Step 1: Tests** : `storekeeper_depart_moves_to_handed_over_generates_code_and_labels_au_magasin`, `deposit_mode_depart_by_storekeeper_still_requires_qr_token_and_photo`, `batch_handover_counts_and_is_idempotent`, `carrier_batch_handover_same_effect`, `second_transit_on_store_trip_is_noop_200`, `transit_without_store_still_repeatable` (Review Focus 1), `carrier_can_change_after_store_depart_but_not_after_transit`, `carrier_freeze_without_store_unchanged`, `offline_batch_with_future_timestamp_is_422`.
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implémenter.** Le lot verrouille chaque colis comme `recordScan` (réutiliser sa logique TRANSIT, pas de copie). Audit `STORE_HANDOVER_BATCH` avec le nombre.
- [ ] **Step 4: Run** → PASS, puis `./mvnw test -Dtest='TrackingService*,TrackingScanConcurrencyIT,Carrier*'`.
- [ ] **Step 5: Commit** `feat(tracking): colis reçu au magasin et remise au voyageur, en lot`.

---

### Task 6: Passage 3 (`STORE_ARRIVAL`) et « Je suis arrivé »

**Files:**
- Create: `V412__tracking_store_arrival_unique.sql`, `tracking/events/StoreArrivalRecordedEvent`, `matching/StoreArrivalTripListener`
- Modify: `TrackingEventType` (+ `STORE_ARRIVAL`, et chaque `switch` sur ce type), `TrackingService#recordScan`, `ParcelSteps`, `dto/TrackingEventResponse` (repli `eventType`), `matching/AnnouncementService#markArrived` (ouvert au porteur), `TrackingController` (endpoint d'arrivée groupée)
- Test: `tracking/StoreArrivalIT`, `matching/MarkArrivedCarrierTest`, `tracking/ParcelStepsTest`

**Interfaces:**
- Consumes: T4, T5, `TripArrivedEvent` (matching), `arrivalStoreId` (T3).
- Produces:
  - Index unique `(bid_id) WHERE event_type='STORE_ARRIVAL'`.
  - `POST /tracking/events` accepte `eventType=STORE_ARRIVAL` (côté ARRIVAL, `offlineTimestamp` accepté) sur un colis HANDED_OVER ou IN_TRANSIT d'un trajet **avec** magasin d'arrivée (sinon 422 `no-arrival-store`) : colis → ARRIVED, `arrivedAt` = maintenant, rejeu → 200 avec l'étape existante et son auteur (écran « déjà reçu »).
  - Par colis : `TripArrivedEvent` avec ce seul colis en cible (push d'arrivée existant). Si `announcement.arrivalInstructions` est vide, le remplir avec « {nom}, {adresse}. {horaires du jour} ».
  - `StoreArrivalRecordedEvent(UUID announcementId, UUID bidId, UUID storeId, UUID actorId)` ; `StoreArrivalTripListener` (AFTER_COMMIT, REQUIRES_NEW) : au premier, passe le trajet ACTIVE/FULL en IN_PROGRESS comme `markArrived` (rendre `applyInProgressTransition` accessible au paquet, ou méthode publique dédiée `AnnouncementService#closeOnArrival(UUID)`), idempotent.
  - `POST /tracking/announcements/{id}/arrived` (porteur ou créateur) : avec magasin d'arrivée → STORE_ARRIVAL pour chaque colis HANDED_OVER/IN_TRANSIT ; sans → délègue à `markArrived`.
  - `markArrived` : accepté pour le créateur **et le porteur** (`loadOwnedAnnouncementForUpdate` garde le créateur seul pour `updateArrivalInstructions`).
  - Anciens clients : `eventType` = `TRANSIT` pour un STORE_ARRIVAL ; `step` = `STORE_ARRIVAL`, `stepLabel` = « Arrivé au magasin de {nom} ».
- Erreurs : 422 `no-arrival-store`, 422 `bid-not-departed` (colis encore ACCEPTED).

- [ ] **Step 1: Tests** : `arrival_storekeeper_receives_parcel_arrived_with_store_instructions`, `second_store_arrival_is_200_with_first_actor`, `departure_storekeeper_cannot_store_arrival_wrong-store`, `store_arrival_without_arrival_store_is_422`, `first_store_arrival_closes_trip_once` (deux colis → une seule transition), `trip_arrived_push_per_parcel`, `delivery_after_store_arrival_works_and_payment_event_has_creator`, `delivery_without_store_arrival_still_works` (passage 3 facultatif), `carrier_arrived_button_with_store_creates_store_arrivals`, `carrier_arrived_button_without_store_marks_arrived`, `carrier_can_mark_arrived_but_not_update_instructions`, `legacy_eventType_is_TRANSIT_step_is_STORE_ARRIVAL`, `offline_store_arrival_future_timestamp_422`.
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implémenter.** Le compilateur signale chaque `switch` sur `TrackingEventType` : traiter `STORE_ARRIVAL` partout (libellés, purge de photos, historique). Audit `SCAN_STORE_ARRIVAL`.
- [ ] **Step 4: Run** → PASS, puis `./mvnw test -Dtest='Tracking*,ParcelScan*,Recipient*,*MarkArrived*,*Arrived*'`.
- [ ] **Step 5: Commit** `feat(tracking): colis reçu au magasin d'arrivée et arrivée groupée du voyageur`.

---

### Task 7: Listes du magasinier et du voyageur

**Files:**
- Create: `company/StoreParcelQuery`, `company/StoreParcelController`, `company/dto/StoreParcelResponse`
- Modify: `company/CarrierAssignmentService#assignedTrips` + `CarrierController` (détail d'un trajet assigné), `company/dto/AssignedTripResponse`
- Test: `company/StoreParcelQueryTest`, `company/StoreParcelControllerIntegrationTest`, `company/CarrierAssignmentServiceTest`

**Interfaces:**
- Consumes: T2 (`acceptedStorekeeperStoreIds`), T3, T4 (masquage), T6.
- Produces:
  - `GET /company/stores/{storeId}/parcels?tab=TO_RECEIVE|TO_DELIVER&q=` (magasinier ACCEPTED de ce magasin, KYC VERIFIED, ou la société) → `List<StoreParcelResponse>` : `bidId`, `trackingNumber`, `content`, `weightKg`, `senderShortName` (prénom + initiale), `recipientShortName` (onglet TO_DELIVER seulement), `status`, `departureDate`, `routeLabel`, `notifyRecipientUrl` (TO_DELIVER seulement, lien `wa.me` vers `recipientPhone` avec message prêt FR/EN, null sans numéro). Jamais de montant.
  - TO_RECEIVE = colis ACCEPTED des trajets dont c'est le magasin de départ + colis HANDED_OVER/IN_TRANSIT des trajets dont c'est le magasin d'arrivée. TO_DELIVER = colis ARRIVED des trajets dont c'est le magasin d'arrivée. Exclure annulés, refusés, livrés. `q` cherche dans le numéro DON-… et les prénoms, insensible à la casse et aux accents.
  - `GET /me/carrier-assignments/{announcementId}` → trajet + `parcels: List<{trackingNumber, content, weightKg, deliveryArea, status}>` + `totalWeightKg` + `departureStore`/`arrivalStore` (sans téléphone). Aucun nom, aucun téléphone, aucun montant.
- Erreurs : 403 `wrong-store`, 404 drapeau éteint.

- [ ] **Step 1: Tests** : `to_receive_lists_departure_accepted_and_arrival_en_route`, `to_deliver_lists_arrived_only`, `search_by_number_and_first_name_accent_insensitive`, `other_store_storekeeper_403`, `response_has_no_amount_and_no_raw_phone_fields`, `notify_url_only_on_to_deliver_and_null_without_phone`, `carrier_trip_detail_lists_parcels_without_names_phones_amounts`, `carrier_trip_detail_of_other_trip_404`.
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implémenter** (requêtes paginées à 100 au plus, tri par date de départ puis numéro). `deliveryArea` = quartier ou ville extraits du libellé de livraison du colis ; si rien d'exploitable, la ville du trajet.
- [ ] **Step 4: Run** → PASS.
- [ ] **Step 5: Commit** `feat(company): colis du magasin et détail du trajet pour le voyageur`.

---

### Task 8: Invitation par lien WhatsApp

**Files:**
- Create: `V413__company_invite_links.sql`, `company/InviteLinkEntity`, `InviteLinkRepository`, `InviteLinkService`, `InviteLinkController`, `InviteLinkPageController`, `dto/InviteLinkResponse`, `dto/InviteLinkPreview`, template HTML de la page publique
- Modify: `config/SecurityConfig` (route publique de la page), `CompanyMemberService` (création du lien PENDING_CONFIRMATION)
- Test: `company/InviteLinkServiceTest`, `company/InviteLinkConcurrencyIT`, `company/InviteLinkControllerIntegrationTest`, `company/InviteLinkPageControllerTest`

**Interfaces:**
- Consumes: T1, T2 (`confirm`, `reject`), `UserEntity#getKycStatus`.
- Produces:
  - Table `company_invite_links` : `company_id`, `role`, `store_id`, `token_hash char(64) UNIQUE`, `expires_at`, `used_at`, `used_by`, `revoked_at`, BaseEntity.
  - `InviteLinkService#create(UUID companyId, CompanyMemberRole role, UUID storeIdOrNull): InviteLinkResponse(String url, OffsetDateTime expiresAt, UUID linkId)` ; `#preview(String token): InviteLinkPreview(String companyName, CompanyMemberRole role, String storeName)` ; `#accept(UUID userId, String token)` ; `#revoke(UUID companyId, UUID linkId)` ; `#listActive(UUID companyId)`.
  - Jeton : 32 octets `SecureRandom`, base64url ; seul le SHA-256 est stocké ; jamais dans un journal ni un audit (audit avec `linkId`). URL = `{yadony.public-base-url}/i/{token}` (réutiliser la base des liens de parrainage).
  - Endpoints : `POST /company/invite-links`, `GET /company/invite-links`, `POST /company/invite-links/{linkId}/revoke` (société) ; `GET /company/invite-links/by-token/{token}`, `POST /company/invite-links/by-token/{token}/accept` (connecté, `hasAnyRole('SENDER','TRAVELER')`) ; page publique `GET /i/{token}` (HTML, sans compte, boutons stores, rien sur la société si le lien est invalide).
  - Accepter : verrou pessimiste sur la ligne du lien, KYC VERIFIED exigé, usage unique, crée un lien `company_members` en `PENDING_CONFIRMATION`, notifie la société.
- Erreurs : 410 `invite-link-invalid` (expiré, utilisé, révoqué ou inconnu : même réponse), 422 `kyc-required`, 422 `invite-self`, 409 `invite-link-limit-reached`, 409 `company-member-exists`.

- [ ] **Step 1: Tests** : `create_returns_url_and_stores_only_hash`, `token_never_in_audit_payload`, `twenty_first_active_link_is_409`, `preview_unknown_expired_used_revoked_all_same_410`, `accept_without_kyc_is_422_and_link_still_usable`, `accept_creates_pending_confirmation_and_notifies_company`, `accept_own_link_is_422`, `accept_twice_second_is_410`, `revoked_link_cannot_be_accepted`, `pending_member_has_no_scan_rights` (via `TrackingActorPolicy`), `concurrent_accepts_only_one_wins` (IT, deux threads), page publique : `valid_link_shows_company_and_store_buttons`, `invalid_link_shows_generic_page`.
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implémenter.** Audit `INVITE_LINK_CREATED|ACCEPTED|REVOKED`. Purge : aucune (soft delete à la révocation suffit).
- [ ] **Step 4: Run** → PASS.
- [ ] **Step 5: Commit** `feat(company): invitation par lien WhatsApp avec confirmation de la société`.

---

### Task 9: Signaler un problème au guichet

**Files:**
- Modify: `signalements/ReportReason` (+ `PARCEL_DAMAGED`, `PARCEL_OPENED`, `WRONG_PARCEL`, `PARCEL_MISSING`), `signalements/ReportService` ou un point d'entrée dédié, `signalements/ReportController`
- Create: `signalements/events/StoreParcelIssueReportedEvent`, listener de notification (société + expéditeur)
- Test: `signalements/StoreParcelIssueIntegrationTest`

**Interfaces:**
- Consumes: `TrackingActorPolicy` (droit de scanner le côté concerné), `ReportService#createReport` / `uploadPhoto` existants, cible `ReportTargetType.BID`.
- Produces: `POST /reports/parcel-issue` `{bidId, reason, photoKey?}` (magasinier du bon côté, ou créateur, ou porteur) → signalement `BID` visible dans la file Signalements de l'admin ; notification à la société et à l'expéditeur ; statut du colis inchangé.
- Erreurs : 403 `wrong-store`, 422 `parcel-issue-reason-invalid`.

- [ ] **Step 1: Tests** : `storekeeper_reports_damaged_with_photo`, `report_without_photo_ok`, `other_store_403`, `bid_status_unchanged`, `company_and_sender_notified_without_phone_in_payload`.
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implémenter** en réutilisant `createReport` (pas de copie). Vérifier d'abord comment la file admin affiche un `BID` ; si elle ne sait pas, le noter dans le rapport pour le plan ADMIN, sans toucher à l'admin.
- [ ] **Step 4: Run** → PASS.
- [ ] **Step 5: Commit** `feat(signalements): problème signalé au guichet du magasin`.

---

### Task 10: Lecture admin

**Files:**
- Modify: `admin/dto/AdminUserDetailResponse` (ou son assembleur), `admin/AdminBidDetailAssembler` + `admin/dto/AdminBidDetailResponse`
- Test: `admin/AdminCompanyStoresIntegrationTest`

**Interfaces:**
- Produces : fiche utilisateur admin d'une société → `stores` (nom, ville, statut, nombre de magasiniers), `members` avec `role` et `storeName`, `activeInviteLinks` (date de création, expiration, rôle ; jamais le jeton). Fiche colis admin → chaque étape porte `actorId`, `actorDisplayName`, `storeName`, `step`. Le téléphone du magasin est visible en admin. Tout sous `hasRole('ADMIN')` (déjà sur `/admin/**`).

- [ ] **Step 1: Tests** : `admin_user_detail_lists_stores_members_roles_links_without_token`, `admin_bid_detail_shows_actor_and_store_per_step`, `non_admin_is_403`.
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implémenter** (champs facultatifs : l'admin actuel les ignore).
- [ ] **Step 4: Run** → PASS, puis `./mvnw test -Dtest='Admin*Detail*'`.
- [ ] **Step 5: Commit** `feat(admin): magasins, rôles et auteur des scans visibles en admin`.

---

### Task 11: Fiches assistant, story, suite complète

**Files:**
- Create: `src/main/resources/assistant/kb/{fr,en}/magasins-magasiniers.md`, `docs/stories-done/story-magasins-magasiniers-back.md`
- Modify: `assistant/kb/{fr,en}/societe-voyageurs.md`, fiche du suivi (`code-retrait.md` ou celle qui décrit les étapes du colis)

- [ ] **Step 1:** Fiche FR + EN (même `id`) : magasins, rôle magasinier, les 4 passages avec les mots de l'app, hors ligne, téléphone du magasin visible dans la fiche colis seulement, lien WhatsApp et confirmation. `routes` : seulement des routes qui existent déjà dans `dony_app/lib/app/router.dart` sur `origin/main` (pas de route inventée ; les nouvelles routes viendront avec le plan APP).
- [ ] **Step 2: Run** `./mvnw test -Dtest='KnowledgeBase*'` → PASS.
- [ ] **Step 3: Run** `./mvnw test` puis `./mvnw test jacoco:report` : 0 rouge, couverture ≥ 90 % globale et sur `company/`.
- [ ] **Step 4:** Story `docs/stories-done/story-magasins-magasiniers-back.md` au format du `CLAUDE.md` du back, avec le pourcentage de couverture.
- [ ] **Step 5: Commit** `docs: fiches assistant et story magasins et magasiniers`.
