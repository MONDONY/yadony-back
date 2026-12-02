# Remise et livraison confirmées — Plan d'implémentation BACK

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Permettre à l'expéditeur et au voyageur de confirmer mutuellement la remise et la livraison d'un colis quand le scan ou le code ont été oubliés, et remplacer toute annulation automatique d'un colis accepté par un litige admin.

**Architecture:** Un sous-package `tracking/declaration/` porte une table `handover_declarations` (une déclaration par colis et par étape), un service de déclarations, un point d'accès « ce que je dois confirmer », et une tâche de relances. Les effets d'une remise ou d'une livraison sont extraits de `TrackingService` dans un composant partagé `ParcelTransitions`, appelé par le scan, le code, les déclarations et la décision admin : l'argent suit exactement les rails actuels. Les litiges passent par `DisputeOpenedEvent` ; tout est derrière le drapeau `yadony.handover-declarations.enabled`.

**Tech Stack:** Spring Boot 3.4, Java 21, PostgreSQL 16, Flyway, JUnit 5 + Mockito, MockMvc, Postgres embarqué (zonky) pour les IT de migration.

**Spec:** `docs/superpowers/specs/2026-11-30-remise-livraison-confirmees-design.md` (validée le 01/12/2026). Maquettes : https://claude.ai/artifact/Ux4RZbRP1qiumn6C89Dd6C

Plans suivants (non couverts ici) : admin (`dony-admin`, 3 boutons sur la fiche litige), puis app (`dony_app`, garde + 11 écrans). Ordre de fusion : **back → admin → app**.

## Global Constraints

- Chemins Java relatifs à `src/main/java/com/yadony/api/`, tests à `src/test/java/com/yadony/api/`.
- Lire le code sur `origin/main` ; travailler dans un worktree `dony-back/.claude/worktrees/remise-livraison-confirmees`, branche `feature/remise-livraison-confirmees`. Jamais de commit sur `main`, jamais de ligne `Co-Authored-By`.
- Un seul `./mvnw` à la fois sur la machine.
- Migration : **V404** (dernière sur origin/main au 01/12 : V403). Revérifier juste avant la PR ; si V404 est prise, renommer en V(n+1).
- Erreurs : `YadonyBusinessException.localized(status, code, messageKey, args…)` (RFC 7807), clés dans `src/main/resources/i18n/messages_{fr,en}.properties`.
- Entités : `extends BaseEntity` + `@Where(clause = "deleted_at IS NULL")`, aucun DELETE physique.
- Audit : `auditService.log(entityType, entityId, action, actorId, Map<String,String>)` pour chaque déclaration, réponse, validation automatique, litige ouvert, décision admin.
- Entre packages : événements Spring uniquement. Les listeners qui touchent à l'argent : `@TransactionalEventListener(phase = AFTER_COMMIT)` + `@Transactional(propagation = REQUIRES_NEW)`.
- Toute écriture sur un colis : sous `bidRepository.lockForUpdate(bidId)` puis relecture.
- Drapeau `yadony.handover-declarations.enabled` : défaut `false` (`application.yml`), `true` en staging (`application-staging.yml`), `true` dans `application-test.yml` pour les IT de la fonctionnalité. Éteint : les points d'accès répondent 404 `feature-disabled`, la tâche de relances ne fait rien, `NoShowScheduler` et `NoShowContestationTimeoutJob` gardent leur comportement actuel.
- Valeurs fixées par la spec :
  - première question à l'expéditeur : **2 h avant** `bid.handoverDeadline` ;
  - relances : **toutes les 2 h, 5 fois**, puis **toutes les heures** ;
  - **pause de nuit 22 h → 7 h** (heure locale) ; une relance tombée dans la pause part à 7 h et compte ;
  - validation automatique de la livraison : **48 h** après la déclaration, seulement si `users.pending_confirmations_seen_at` n'est pas null, sinon litige `DELIVERY_UNCONFIRMED` à 48 h ; le délai de 48 h n'est pas suspendu la nuit ;
  - rappels livraison à l'expéditeur : **24 h et 44 h** après la déclaration (pause de nuit appliquée) ;
  - litige `HANDOVER_UNCONFIRMED` : **départ du trajet + 24 h** sans remise confirmée ;
  - tâche de relances : toutes les **15 min**.
- Fuseau : remise → `TripTimezones.zoneOf(announcement.getTimezone())` ; livraison → `TripTimezones.zoneOf(TripTimezones.resolve(announcement.getArrivalCity(), announcement.getArrivalCountryCode(), lookup))`, repli sur le fuseau du trajet. (Aucun fuseau utilisateur n'existe en base.)
- Couverture JaCoCo ≥ 90 % sur le code ajouté ; `./mvnw test` vert avant chaque commit.

## Review Focus

1. **Double versement** — une livraison confirmée par déclaration alors qu'un code est saisi au même instant (ou deux « Reçu » concurrents) : un seul `COMPLETED`, un seul `DeliveryConfirmedEvent`. → test de concurrence Task 6.
2. **« J'ai tout reçu » sur une liste périmée** — un des colis a été scanné, retiré ou annulé entre l'affichage et la certification : 422 `declaration-list-stale`, **rien** n'est confirmé (tout ou rien). → Task 5.
3. **Pause de nuit et changement d'heure** — une relance calculée à 21 h 30 pour 23 h 30 part à 7 h le lendemain, y compris la nuit du passage à l'heure d'hiver. → Task 7.
4. **Déclaration sur un colis déjà scanné ou livré par code** — la déclaration ouverte passe `SUPERSEDED` et disparaît de la liste en attente ; aucune relance ne repart. → Tasks 4 et 7.
5. **Drapeau éteint en prod** — aucun changement de comportement : `NoShowScheduler` annule toujours, aucun point d'accès n'est visible. → Task 8.

---

### Task 1: Migration, entité, dépôt

**Files:**
- Create: `src/main/resources/db/migration/V404__handover_declarations.sql`
- Create: `tracking/declaration/HandoverDeclarationEntity.java`, `HandoverDeclarationRepository.java`, `DeclarationStage.java`, `DeclarationStatus.java`, `DeclarationParty.java`
- Modify: `tracking/ScanMethod.java` (ajout `DECLARATION`), `auth/UserEntity.java` (champ `pendingConfirmationsSeenAt`)
- Test: `tracking/declaration/HandoverDeclarationPostgresIT.java`

**Interfaces:**
- Produces:
  - `enum DeclarationStage { HANDOVER, DELIVERY }`
  - `enum DeclarationParty { SENDER, TRAVELER }`
  - `enum DeclarationStatus { ASKED, PENDING, CONFIRMED, AUTO_CONFIRMED, DENIED, CONTESTED, WITHDRAWN, SUPERSEDED }` — `ASKED` = question posée au déclarant, pas encore de réponse ; `PENDING` = déclaré, attend l'autre partie ; `DENIED` = l'autre partie dit « pas reçu ».
  - `Set<DeclarationStatus> OPEN = EnumSet.of(ASKED, PENDING, DENIED)` (constante statique de `DeclarationStatus`)
  - Entité `HandoverDeclarationEntity` : `UUID bidId`, `UUID announcementId`, `DeclarationStage stage`, `DeclarationParty declaredBy`, `UUID declarerId` (nullable tant que `ASKED`), `DeclarationStatus status`, `LocalDateTime declaredAt`, `LocalDateTime respondedAt`, `String responsePhotoKey`, `String declarationPhotoKey`, `LocalDateTime autoConfirmAt`, `int reminderCount`, `LocalDateTime nextReminderAt`, `UUID disputeId` (toutes les dates en UTC).
  - `HandoverDeclarationRepository extends JpaRepository<HandoverDeclarationEntity, UUID>` :
    - `Optional<HandoverDeclarationEntity> findOpenByBidIdAndStage(UUID bidId, DeclarationStage stage)` (`@Query` sur `status IN OPEN`)
    - `List<HandoverDeclarationEntity> findByIdIn(Collection<UUID> ids)`
    - `List<HandoverDeclarationEntity> findDueReminders(LocalDateTime now)` (`next_reminder_at <= now AND status IN ('ASKED','PENDING','DENIED')`)
    - `List<HandoverDeclarationEntity> findDueAutoConfirm(LocalDateTime now)` (`stage='DELIVERY' AND status='PENDING' AND auto_confirm_at <= now`)
  - `UserEntity.getPendingConfirmationsSeenAt()/setPendingConfirmationsSeenAt(LocalDateTime)`

- [ ] **Step 1: Write the failing test** `HandoverDeclarationPostgresIT` (modèle : `matching/BoatTripPostgresIT`, Postgres zonky + Flyway + `ddl-auto=validate`) :
  - `migrationApplies_andEntityValidates()` : le contexte démarre (validation Hibernate du schéma).
  - `secondOpenDeclarationForSameBidAndStage_isRejected()` : insérer deux lignes `status='PENDING'`, même `bid_id`, `stage='HANDOVER'` → `DataIntegrityViolationException`.
  - `closedDeclarationDoesNotBlockNewOne()` : une ligne `WITHDRAWN` + une `PENDING` même colis/étape → OK.
  - `trackingEventAcceptsDeclarationScanMethod()` : insert `tracking_events.scan_method='DECLARATION'` → OK.
- [ ] **Step 2: Run** `./mvnw test -Dtest=HandoverDeclarationPostgresIT` → FAIL (table absente).
- [ ] **Step 3: Write V404** :
  - table `handover_declarations` (colonnes ci-dessus en snake_case, `stage`/`declared_by`/`status` en `VARCHAR(20)` avec `CHECK`, FK `bid_id → bids(id)`, colonnes `created_at`/`updated_at` NOT NULL, `deleted_at`) ;
  - index unique partiel `uq_open_declaration_per_bid_stage ON handover_declarations (bid_id, stage) WHERE status IN ('ASKED','PENDING','DENIED') AND deleted_at IS NULL` ;
  - index `ix_handover_declarations_next_reminder ON (next_reminder_at) WHERE status IN ('ASKED','PENDING','DENIED')` ;
  - `ALTER TABLE users ADD COLUMN pending_confirmations_seen_at TIMESTAMP NULL` ;
  - `ALTER TABLE tracking_events DROP CONSTRAINT tracking_events_scan_method_check`, puis la recréer avec `scan_method IN ('QR','MANUAL','DECLARATION')` (la colonne fait `VARCHAR(10)` : `DECLARATION` fait 11 caractères → `ALTER COLUMN scan_method TYPE VARCHAR(20)` avant).
- [ ] **Step 4: Write entity, enums, repository, `ScanMethod.DECLARATION`, champ `UserEntity`.**
- [ ] **Step 5: Run** le test → PASS ; puis `./mvnw test -Dtest='Tracking*'` → PASS (H2 : vérifier que `application-test.yml` crée bien la colonne, sinon ajouter la colonne au schéma H2 utilisé par le profil test).
- [ ] **Step 6: Commit** `feat(tracking): table handover_declarations (V404)` — inclure aussi la spec `docs/superpowers/specs/2026-11-30-remise-livraison-confirmees-design.md` et ce plan.

### Task 2: Effets partagés `ParcelTransitions`

**Files:**
- Create: `tracking/ParcelTransitions.java` (`@Component`, même package que `TrackingService`)
- Modify: `tracking/TrackingService.java:311-461` (`recordScan`) et `:850-950` (`confirmDelivery`) pour déléguer
- Test: `tracking/ParcelTransitionsTest.java` ; les tests existants `TrackingServiceTest`, `ConfirmDeliveryBeforeDepartureIntegrationTest`, `DepartScanSenderNoShowIT` restent verts sans modification

**Interfaces:**
- Produces:
  - `record HandoverInput(BidEntity bid, AnnouncementEntity announcement, UUID travelerId, ScanMethod method, String photoKey, Double gpsLat, Double gpsLon, String gpsLabel, LocalDateTime offlineTimestamp, String auditSource)`
  - `TrackingEventEntity ParcelTransitions.markHandedOver(HandoverInput in)` — précondition : colis `ACCEPTED`, verrou pris par l'appelant. Fait **exactement** ce que fait aujourd'hui `recordScan` après l'insert : event `DEPART`, audit `SCAN_DEPART`, `HANDED_OVER`, `HandoverScan` + `handoverBlockers.onHandover`, code de retrait + notification `CONFIRMATION_CODE_READY` + `ParcelDepartedEvent` si pas de code, `ParcelDepositedEvent` si `PayoutTrigger.DEPOSIT`.
  - `record DeliveryInput(BidEntity bid, UUID travelerId, UUID actorId, ScanMethod method, String photoKey, Double gpsLat, Double gpsLon, String gpsLabel, String auditAction)`
  - `TrackingEventEntity ParcelTransitions.markDelivered(DeliveryInput in)` — efface le code, `COMPLETED`, event `ARRIVEE`, `DeliveryConfirmedEvent(bidId, senderId, travelerId)`, audit `auditAction` (`DELIVERY_CONFIRMED` pour le code).
  - `void ParcelTransitions.assertTripDeparted(BidEntity, AnnouncementEntity, UserEntity actor)` — déplacé tel quel depuis `TrackingService` (recette comprise).
- Consumes: rien de neuf.

- [ ] **Step 1: Write the failing tests** `ParcelTransitionsTest` (Mockito) :
  - `markHandedOver_fromAccepted_setsHandedOver_generatesCode_publishesParcelDeparted()`
  - `markHandedOver_depositPayout_publishesParcelDeposited()`
  - `markHandedOver_existingCode_keepsCode_noParcelDeparted()`
  - `markHandedOver_declarationMethod_recordsScanMethodDeclaration()`
  - `markDelivered_setsCompleted_clearsCode_publishesDeliveryConfirmedOnce()`
- [ ] **Step 2: Run** `./mvnw test -Dtest=ParcelTransitionsTest` → FAIL (classe absente).
- [ ] **Step 3: Extract** — déplacer le corps sans changer l'ordre des effets ; `TrackingService` injecte `ParcelTransitions` par constructeur.
- [ ] **Step 4: Run** `./mvnw test -Dtest='ParcelTransitionsTest,TrackingService*,ConfirmDelivery*,DepartScan*'` → PASS.
- [ ] **Step 5: Commit** `refactor(tracking): extraire les effets de remise et de livraison`.

### Task 3: Litiges et signalements d'absence

**Files:**
- Modify: `disputes/DisputeTypes.java`, `disputes/DisputeService.java`, `disputes/DisputeOpenedEventListener.java`
- Create: `disputes/DeclarationDisputeWithdrawnListener.java`, `tracking/declaration/events/DeclarationDisputeWithdrawnEvent.java`, `tracking/AbsenceReportLookup.java`, `cancellation/CancellationAbsenceReportLookup.java`
- Test: `disputes/DisputeServiceDeclarationTypesTest.java`, `cancellation/CancellationAbsenceReportLookupTest.java`

**Interfaces:**
- Produces:
  - `DisputeTypes` : `HANDOVER_DENIED`, `DELIVERY_DENIED_CONTESTED`, `HANDOVER_UNCONFIRMED`, `DELIVERY_UNCONFIRMED`, `SENDER_NO_SHOW_UNCONTESTED` ; `static boolean isDeclarationType(String)` ; `static boolean allowsParcelDecision(String)` (vrai pour ces 5 types).
  - `DisputeEntity DisputeService.openTypedDispute(UUID bidId, UUID senderId, UUID travelerId, String type)` — idempotent via `findByBidIdAndType`, `OPEN`, `refundFrozen=true`, audit `DECLARATION_DISPUTE_OPENED` avec le type.
  - `DisputeOpenedEventListener` : branche `isDeclarationType` → `openTypedDispute` (avant les branches existantes).
  - `record DeclarationDisputeWithdrawnEvent(UUID bidId, String disputeType, UUID actorId)` ; listener → litige `OPEN` de ce type passé `RESOLVED`, `resolutionType = "WITHDRAWN_BY_PARTY"`, audit, `DisputeResolvedEvent`.
  - `interface AbsenceReportLookup { boolean hasOpenAbsenceReport(UUID bidId, DeclarationStage stage); }` ; implémentation `cancellation/` : `HANDOVER` → `SENDER_NO_SHOW` en `PENDING_CONFIRMATION` ; `DELIVERY` → `RECIPIENT_NO_SHOW` ou `TRAVELER_DELIVERY_NO_SHOW` non clos.

- [ ] **Step 1: Write the failing tests**:
  - `openTypedDispute_createsOpenFrozenDispute_idempotentPerType()`
  - `listener_declarationType_routesToOpenTypedDispute()`
  - `listener_senderNoShowContested_stillRoutesToOpenSenderNoShowDispute()` (non-régression)
  - `withdrawnEvent_resolvesOnlyOpenDisputeOfThatType()`
  - `lookup_handover_trueWhenSenderNoShowPending_falseWhenResolved()`
  - `lookup_delivery_trueWhenRecipientNoShowOpen()`
- [ ] **Step 2: Run** `./mvnw test -Dtest='DisputeServiceDeclarationTypesTest,CancellationAbsenceReportLookupTest'` → FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** → PASS, puis `./mvnw test -Dtest='Dispute*'` → PASS.
- [ ] **Step 5: Commit** `feat(disputes): litiges issus des déclarations`.

### Task 4: Déclarations de remise

**Files:**
- Create: `tracking/declaration/HandoverDeclarationService.java`, `tracking/declaration/DeclarationProperties.java`, `tracking/declaration/ReminderSchedule.java`, `tracking/declaration/events/DeclarationChangedEvent.java`
- Modify: `application.yml`, `application-staging.yml`, `src/test/resources/application-test.yml`
- Test: `tracking/declaration/HandoverDeclarationServiceHandoverTest.java`, `tracking/declaration/ReminderScheduleTest.java`

**Interfaces:**
- Produces:
  - `@ConfigurationProperties("yadony.handover-declarations") record DeclarationProperties(boolean enabled, Duration firstAskBeforeDeadline /*2h*/, Duration slowInterval /*2h*/, int slowCount /*5*/, Duration fastInterval /*1h*/, LocalTime quietStart /*22:00*/, LocalTime quietEnd /*07:00*/, Duration autoConfirmAfter /*48h*/, List<Duration> deliveryReminders /*24h,44h*/, Duration unconfirmedHandoverAfterDeparture /*24h*/, String cron /*0 0/15 * * * * */)`
  - `final class ReminderSchedule` : `static LocalDateTime nextAfter(LocalDateTime lastUtc, int remindersSent, DeclarationProperties p, ZoneId zone)` — intervalle `slowInterval` tant que `remindersSent < slowCount`, sinon `fastInterval`, puis `static LocalDateTime outOfQuietHours(LocalDateTime utc, ZoneId zone, LocalTime start, LocalTime end)` qui repousse à `end` local du jour concerné.
  - `HandoverDeclarationService` :
    - `HandoverDeclarationEntity askSender(UUID bidId)` — crée `ASKED` (`declaredBy=SENDER`, `nextReminderAt = outOfQuietHours(now)`), idempotent si une déclaration ouverte existe. Appelé par la tâche (Task 7).
    - `HandoverDeclarationEntity declareHandedOver(UUID bidId, String senderFirebaseUid)` — spontané ou réponse « Oui » : `PENDING`, `declarerId=sender`, `declaredAt=now`, `reminderCount=0`, `nextReminderAt=outOfQuietHours(now)` (le voyageur est relancé tout de suite), notifie le voyageur.
    - `void answerNotYet(UUID declarationId, String firebaseUid)` — reste `ASKED`, `nextReminderAt = nextAfter(...)`.
    - `HandoverDeclarationEntity confirmHandover(UUID declarationId, String travelerFirebaseUid, String photoKey /*nullable*/)` — `CONFIRMED` + `ParcelTransitions.markHandedOver(method=DECLARATION)`.
    - `HandoverDeclarationEntity denyHandover(UUID declarationId, String travelerFirebaseUid)` — `DENIED` + `DisputeOpenedEvent(bidId, senderId, travelerId, DisputeTypes.HANDOVER_DENIED)`, notifie l'expéditeur.
    - `void withdrawHandover(UUID declarationId, String senderFirebaseUid)` — depuis `DENIED` : `WITHDRAWN` + `DeclarationDisputeWithdrawnEvent(bidId, HANDOVER_DENIED, actorId)`.
    - `void correctToReceived(UUID declarationId, String travelerFirebaseUid, String photoKey)` — depuis `DENIED` : comme `confirmHandover` + `DeclarationDisputeWithdrawnEvent`.
    - `void supersedeIfOpen(UUID bidId, DeclarationStage stage)` — appelé par `recordScan`/`confirmDelivery` (Task 2 les modifie) : passe la déclaration ouverte en `SUPERSEDED`.
  - `record DeclarationChangedEvent(UUID declarationId, UUID bidId, DeclarationStage stage, DeclarationStatus status, UUID actorId)` publié à chaque changement (consommé par Task 9 pour le message système).
- Consumes: `ParcelTransitions.markHandedOver(HandoverInput)` (Task 2) ; `DisputeTypes.HANDOVER_DENIED` et `DeclarationDisputeWithdrawnEvent` (Task 3).
- Consumes aussi : `AbsenceReportLookup` (Task 3), injecté par liste comme `HandoverBlocker`.
- Gardes (codes 422 sauf mention) : `feature-disabled` (404), `forbidden` (403, mauvaise partie), `declaration-not-open` (409), `bid-not-accepted`, `absence-report-open` (un `AbsenceReportLookup` répond vrai pour ce colis et cette étape).

- [ ] **Step 1: Write the failing tests** `ReminderScheduleTest` :
  - `firstFiveRemindersAreTwoHoursApart()` (0→1 … 4→5 : +2 h)
  - `fromSixthReminderOnIntervalIsOneHour()`
  - `reminderFallingAt2330Paris_movesTo0700NextDay()`
  - `reminderAt0630_movesTo0700SameDay()`
  - `dstNightOct2026_paris_stillLandsAt0700Local()` (nuit du 24 au 25/10/2026)
  - `abidjanZone_utcPlus0_quietHoursComputedInLocalTime()`
- [ ] **Step 2: Write the failing tests** `HandoverDeclarationServiceHandoverTest` (Mockito) :
  - `declareHandedOver_byStranger_isForbidden()`
  - `declareHandedOver_whenAbsenceReportOpen_isRejected_absenceReportOpen()`
  - `declareHandedOver_createsPending_notifiesTraveler_publishesChanged()`
  - `declareHandedOver_twice_isIdempotent_returnsSameDeclaration()`
  - `confirmHandover_callsMarkHandedOverWithDeclarationMethod_andConfirms()`
  - `confirmHandover_withoutPhoto_isAccepted()`
  - `denyHandover_opensDisputeHandoverDenied_andNotifiesSender()`
  - `withdrawHandover_fromDenied_withdrawsAndClosesDispute()`
  - `correctToReceived_fromDenied_confirmsAndClosesDispute()`
  - `supersedeIfOpen_marksSuperseded_noEffect()`
- [ ] **Step 3: Run** `./mvnw test -Dtest='ReminderScheduleTest,HandoverDeclarationServiceHandoverTest'` → FAIL.
- [ ] **Step 4: Implement** properties (+ valeurs YAML), `ReminderSchedule`, méthodes de remise du service ; appeler `supersedeIfOpen` depuis `TrackingService.recordScan` (après création du `DEPART`) et `confirmDelivery`.
- [ ] **Step 5: Run** les deux tests + `TrackingService*` → PASS.
- [ ] **Step 6: Commit** `feat(tracking): déclarations de remise`.

### Task 5: « J'ai tout reçu » et photos après coup

**Files:**
- Modify: `tracking/declaration/HandoverDeclarationService.java`
- Test: `tracking/declaration/HandoverDeclarationServiceConfirmAllTest.java`

**Interfaces:**
- Produces:
  - `List<HandoverDeclarationEntity> confirmAll(UUID announcementId, List<UUID> declarationIds, String travelerFirebaseUid)` — tout ou rien, dans **une** transaction, verrous des colis pris dans l'ordre croissant des `bidId`.
  - `void attachPhoto(UUID declarationId, String photoKey, String firebaseUid)` — déclaration `CONFIRMED` du voyageur ; enregistre `responsePhotoKey` et pose la photo sur l'event `DEPART` si elle est vide ; clé validée comme `validatedPhotoKey` (préfixe `tracking/{bidId}/`).

- [ ] **Step 1: Write the failing tests**:
  - `confirmAll_allPending_confirmsEveryOne_andCallsMarkHandedOverForEach()`
  - `confirmAll_oneAlreadySuperseded_rejectsWithDeclarationListStale_andConfirmsNone()`
  - `confirmAll_declarationFromAnotherAnnouncement_isForbidden()`
  - `confirmAll_emptyList_isRejected()`
  - `attachPhoto_onConfirmedDeclaration_setsPhotoOnDepartEvent()`
  - `attachPhoto_foreignKeyPrefix_isRejected()`
- [ ] **Step 2: Run** `./mvnw test -Dtest=HandoverDeclarationServiceConfirmAllTest` → FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** → PASS.
- [ ] **Step 5: Commit** `feat(tracking): confirmer tous les colis d'un trajet`.

### Task 6: Déclarations de livraison

**Files:**
- Modify: `tracking/declaration/HandoverDeclarationService.java`
- Test: `tracking/declaration/HandoverDeclarationServiceDeliveryTest.java`, `tracking/declaration/DeliveryDeclarationConcurrencyPostgresIT.java`

**Interfaces:**
- Produces:
  - `HandoverDeclarationEntity declareDelivered(UUID bidId, String travelerFirebaseUid, String photoKey /*nullable*/)` — après `ParcelTransitions.assertTripDeparted` ; colis `HANDED_OVER|IN_TRANSIT|ARRIVED` ; `PENDING`, `autoConfirmAt = declaredAt + 48h`, `nextReminderAt = outOfQuietHours(declaredAt + 24h)` ; notifie l'expéditeur.
  - `void answerDeliveryNotYet(UUID declarationId, String travelerFirebaseUid)` — question `ASKED` posée au voyageur (Task 7) : reste `ASKED`, relance suivante.
  - `HandoverDeclarationEntity confirmDelivery(UUID declarationId, String senderFirebaseUid)` — `CONFIRMED` + `markDelivered(method=DECLARATION, auditAction="DELIVERY_CONFIRMED_BY_SENDER")`.
  - `HandoverDeclarationEntity senderReceived(UUID bidId, String senderFirebaseUid)` — sans déclaration du voyageur, après départ : `markDelivered(..., "DELIVERY_CONFIRMED_BY_SENDER")`, déclaration ouverte éventuelle → `CONFIRMED`.
  - `void denyDelivery(UUID declarationId, String senderFirebaseUid)` — `DENIED`, notifie le voyageur (écran 8).
  - `void contestDeliveryDenial(UUID declarationId, String travelerFirebaseUid)` — `CONTESTED` + `DisputeOpenedEvent(..., DisputeTypes.DELIVERY_DENIED_CONTESTED)`.
  - `void withdrawDelivery(UUID declarationId, String travelerFirebaseUid)` — `WITHDRAWN`, colis inchangé.
  - `void autoConfirmOrEscalate(UUID declarationId, Instant now)` — appelé par la tâche (Task 7) : si `users.pending_confirmations_seen_at` de l'expéditeur non null → `AUTO_CONFIRMED` + `markDelivered(..., "DELIVERY_AUTO_CONFIRMED")` ; sinon `CONTESTED` + `DisputeOpenedEvent(..., DisputeTypes.DELIVERY_UNCONFIRMED)`.

- [ ] **Step 1: Write the failing tests** (Mockito) :
  - `declareDelivered_beforeDeparture_isRejectedTripNotDeparted()`
  - `declareDelivered_setsAutoConfirmAt48hAndFirstReminderAt24h()`
  - `declareDelivered_whenRecipientNoShowOpen_isRejected_absenceReportOpen()`
  - `confirmDelivery_bySender_marksDelivered_auditDeliveryConfirmedBySender()`
  - `senderReceived_withoutDeclaration_marksDelivered()`
  - `denyDelivery_thenContest_opensDeliveryDeniedContested()`
  - `denyDelivery_thenWithdraw_leavesParcelStatusUnchanged()`
  - `autoConfirm_senderAppSeen_autoConfirms_auditDeliveryAutoConfirmed()`
  - `autoConfirm_senderAppNeverSeen_opensDeliveryUnconfirmedDispute_noPayout()`
  - `autoConfirm_onAlreadyConfirmed_isNoOp()`
- [ ] **Step 2: Write the failing IT** `DeliveryDeclarationConcurrencyPostgresIT` : `codeAndDeclarationConfirmedConcurrently_onlyOneCompleted_oneDeliveryConfirmedEvent()` (deux threads : `TrackingService.confirmDelivery` avec le bon code et `confirmDelivery(declarationId)` ; `@RecordApplicationEvents` → exactement 1 `DeliveryConfirmedEvent`, le perdant reçoit 409/422).
- [ ] **Step 3: Run** `./mvnw test -Dtest='HandoverDeclarationServiceDeliveryTest,DeliveryDeclarationConcurrencyPostgresIT'` → FAIL.
- [ ] **Step 4: Implement** (le verrou du colis sérialise ; après verrou, relire le statut du colis et de la déclaration).
- [ ] **Step 5: Run** → PASS.
- [ ] **Step 6: Commit** `feat(tracking): déclarations de livraison et validation à 48 h`.

### Task 7: Tâche de relances

**Files:**
- Create: `tracking/declaration/DeclarationReminderScheduler.java`, `tracking/declaration/DeclarationReminderRunner.java`
- Modify: `notifications/NotificationTexts.java`, `i18n/messages_fr.properties`, `i18n/messages_en.properties`
- Test: `tracking/declaration/DeclarationReminderRunnerTest.java`

**Interfaces:**
- Produces:
  - `DeclarationReminderScheduler.run()` — `@Scheduled(cron = "${yadony.handover-declarations.cron}", zone = "UTC")`, sort si `!enabled`, appelle `runAt(Instant now)` ; chaque colis traité par le runner dans sa propre transaction (`REQUIRES_NEW`, modèle `HandoverDeadlineExpiryRunner`), erreur d'un colis = log + continue.
  - `DeclarationReminderRunner` :
    - `void askSendersDue(Instant now)` — colis `ACCEPTED`, sans `DEPART`, sans déclaration ouverte, `handoverDeadline - 2h <= now`, trajet non parti → `askSender`.
    - `void remind(UUID declarationId, Instant now)` — envoie la notification adaptée (`ASKED` côté expéditeur : « Avez-vous remis votre colis à {0} ? » ; `PENDING` remise côté voyageur : « {0} dit vous avoir remis son colis » ; `PENDING` livraison côté expéditeur : « {0} dit avoir livré votre colis ») avec `data.type = "HANDOVER_CONFIRMATION_PENDING"` et `bidId` ; `reminderCount++` ; `nextReminderAt = nextAfter(...)` (livraison : uniquement aux échéances 24 h / 44 h, puis null).
    - `void escalateUnconfirmedHandovers(Instant now)` — colis `ACCEPTED` sans `DEPART`, trajet parti depuis ≥ 24 h, pas de remise confirmée, pas déjà de litige `HANDOVER_UNCONFIRMED` → `DisputeOpenedEvent(HANDOVER_UNCONFIRMED)`, déclaration ouverte → `CONTESTED`.
    - `void autoConfirmDue(Instant now)` — `findDueAutoConfirm` → `autoConfirmOrEscalate`.
    - `void askTravelersDeliveryDue(Instant now)` — colis `HANDED_OVER|IN_TRANSIT|ARRIVED`, `arrivalDate` passée (fin de journée dans le fuseau d'arrivée), sans déclaration de livraison ouverte → déclaration `DELIVERY` `ASKED` côté voyageur.
  - `NotificationTexts.handoverQuestion(Messages, String travelerName)`, `handoverDeclared(Messages, String senderName)`, `deliveryDeclared(Messages, String travelerName)`, `handoverDenied(Messages, String travelerName)`, `deliveryDenied(Messages, String senderName)` → `NotificationText(title, body)`.

- [ ] **Step 1: Write the failing tests**:
  - `askSendersDue_twoHoursBeforeDeadline_createsAskedDeclaration()`
  - `askSendersDue_departAlreadyScanned_doesNothing()`
  - `remind_sixthReminder_nextIsOneHourLater()`
  - `remind_at2315Paris_nextReminderAt0700()`
  - `remind_supersededDeclaration_sendsNothing()`
  - `remind_payloadTypeIsHandoverConfirmationPending()`
  - `escalate_tripDeparted25hAgo_noDepart_opensHandoverUnconfirmedOnce()`
  - `escalate_tripDeparted23hAgo_doesNothing()`
  - `autoConfirmDue_delegatesToAutoConfirmOrEscalate()`
  - `askTravelersDeliveryDue_afterArrivalDate_createsAskedDelivery()`
  - `oneFailingBid_doesNotStopTheBatch()`
  - `flagOff_runDoesNothing()`
- [ ] **Step 2: Run** `./mvnw test -Dtest=DeclarationReminderRunnerTest` → FAIL.
- [ ] **Step 3: Implement** (+ clés i18n FR/EN ; ajouter `cron: "-"` dans `application-test.yml`).
- [ ] **Step 4: Run** → PASS.
- [ ] **Step 5: Commit** `feat(tracking): relances des déclarations`.

### Task 8: Fin des annulations automatiques (derrière le drapeau)

**Files:**
- Modify: `matching/NoShowScheduler.java:74-98`, `cancellation/NoShowContestationTimeoutJob.java:59-76`
- Test: `matching/NoShowSchedulerTest.java` (ajouts), `cancellation/NoShowContestationTimeoutJobTest.java` (ajouts)

**Interfaces:**
- Consumes: `DisputeTypes.HANDOVER_UNCONFIRMED`, `SENDER_NO_SHOW_UNCONTESTED`, `DisputeOpenedEvent` (Task 3) ; `DeclarationProperties.enabled()` lu via `@Value("${yadony.handover-declarations.enabled:false}")` (pas d'injection cross-package).
- Comportement drapeau allumé :
  - `NoShowScheduler.detectNoShowsAt` ne fait **plus rien** (ni `recordTravelerNoShow`, ni `expireUnconfirmedCashHandover`) : l'escalade est faite par `DeclarationReminderRunner.escalateUnconfirmedHandovers` (Task 7), espèces comprises.
  - `NoShowContestationTimeoutJob.confirm` : au lieu de `CONFIRMED` + `CancellationConfirmedEvent`, la déclaration d'absence passe `CancellationStatus.CONTESTED` (valeur existante : le litige prend le relais comme pour une contestation ; aucune contrainte SQL à étendre) et publie `DisputeOpenedEvent(bidId, senderId, travelerId, SENDER_NO_SHOW_UNCONTESTED)`.

- [ ] **Step 1: Write the failing tests**:
  - `flagOn_cardBidPastDeadlineTripDeparted_noTravelerNoShowRecorded()`
  - `flagOn_cashBidPastDeadline_notExpired()`
  - `flagOff_behaviourUnchanged_travelerNoShowRecorded()` et `flagOff_cashExpired()`
  - `timeoutJob_flagOn_opensSenderNoShowUncontestedDispute_noCancellationConfirmedEvent()`
  - `timeoutJob_flagOff_confirmsAsBefore()`
- [ ] **Step 2: Run** `./mvnw test -Dtest='NoShowSchedulerTest,NoShowContestationTimeoutJobTest'` → FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** → PASS.
- [ ] **Step 5: Commit** `feat(cancellation): litige au lieu d'annulation automatique`.

### Task 9: Points d'accès, liste en attente, message système

**Files:**
- Create: `tracking/declaration/HandoverDeclarationController.java`, `tracking/declaration/PendingConfirmationsService.java`, `tracking/declaration/dto/PendingConfirmationDto.java`, `tracking/declaration/dto/DeclareRequest.java`, `tracking/declaration/dto/RespondRequest.java`, `tracking/declaration/dto/ConfirmAllRequest.java`, `tracking/declaration/dto/DeclarationResponse.java`, `messaging/DeclarationSystemMessageListener.java`
- Test: `tracking/declaration/HandoverDeclarationControllerIT.java`, `tracking/declaration/PendingConfirmationsServiceTest.java`, `messaging/DeclarationSystemMessageListenerTest.java`

**Interfaces:**
- Produces (tous `@AuthenticationPrincipal String firebaseUid`, `@PreAuthorize("isAuthenticated()")`) :
  - `GET /me/pending-confirmations` → `List<PendingConfirmationDto>` et pose `users.pending_confirmations_seen_at = now`.
    - `record PendingConfirmationDto(UUID declarationId, String kind, UUID bidId, UUID announcementId, String tripLabel, String counterpartName, String counterpartInitials, String parcelSummary /*"Vêtements · 5 kg"*/, String trackingNumber, LocalDateTime declaredAt, LocalDateTime autoConfirmAt, String declarationPhotoUrl /*presignée, nullable*/)`
    - `kind` ∈ `ASK_SENDER_HANDOVER` (écran 1), `CONFIRM_HANDOVER` (écran 2, groupé par `announcementId` côté app), `HANDOVER_DENIED_NOTICE` (écran 5), `ASK_TRAVELER_DELIVERY` (écran 6), `CONFIRM_DELIVERY` (écran 7), `DELIVERY_DENIED` (écran 8). Tri : `declaredAt` croissant.
    - `HANDOVER_DENIED_NOTICE` n'apparaît qu'une fois : le `POST …/respond` `ACKNOWLEDGE` le retire (champ `noticeAcknowledgedAt` — ajouter la colonne `notice_acknowledged_at` dans V404).
  - `POST /tracking/{bidId}/declarations` body `DeclareRequest(@NotNull String action /*HANDED_OVER|DELIVERED|RECEIVED*/, String photoKey)` → `DeclarationResponse`.
  - `POST /tracking/declarations/{id}/respond` body `RespondRequest(@NotNull String action /*NOT_YET|CONFIRM|DENY|CONTEST|WITHDRAW|CORRECT_TO_RECEIVED|ACKNOWLEDGE*/, String photoKey)` → `DeclarationResponse`.
  - `POST /tracking/announcements/{announcementId}/declarations/confirm-all` body `ConfirmAllRequest(@NotEmpty List<UUID> declarationIds)` → `List<DeclarationResponse>`.
  - `POST /tracking/declarations/{id}/photo` body `{ "photoKey": "…" }` → 204.
  - `record DeclarationResponse(UUID id, UUID bidId, String stage, String status, LocalDateTime autoConfirmAt)`
  - `DeclarationSystemMessageListener` : `@TransactionalEventListener(AFTER_COMMIT) @Async` sur `DeclarationChangedEvent` → `firestoreService.addSystemMessage(conv.getFirestoreConversationId(), texte)` (clés `conversation.declaration.<stage>.<status>` FR/EN).

- [ ] **Step 1: Write the failing IT** `HandoverDeclarationControllerIT` (`@SpringBootTest @ActiveProfiles("test") @AutoConfigureMockMvc @RecordApplicationEvents`, modèle `ConfirmDeliveryBeforeDepartureIntegrationTest`) :
  - `fullHandoverFlow_senderDeclares_travelerSeesPending_confirms_bidHandedOver()`
  - `pendingConfirmations_setsSeenAt()`
  - `confirmAll_happyPath_returnsAllConfirmed()`
  - `travelerDenies_disputeOpened_senderSeesNoticeOnce_thenAcknowledges()`
  - `deliveryFlow_travelerDeclares_senderConfirms_completed_deliveryConfirmedEventPublished()`
  - `respond_onOtherUsersDeclaration_returns403ProblemJson()`
  - `flagOff_endpointsReturn404()`
- [ ] **Step 2: Write the failing unit tests** `PendingConfirmationsServiceTest` (un test par `kind`, + `supersededNotListed()`, + `sortedByDeclaredAt()`) et `DeclarationSystemMessageListenerTest` (`postsOneSystemMessagePerChange()`, `noConversation_noop()`).
- [ ] **Step 3: Run** `./mvnw test -Dtest='HandoverDeclarationControllerIT,PendingConfirmationsServiceTest,DeclarationSystemMessageListenerTest'` → FAIL.
- [ ] **Step 4: Implement** (contrôleur fin ; toute la logique dans les services ; ajouter `notice_acknowledged_at` à V404 tant qu'elle n'est pas fusionnée).
- [ ] **Step 5: Run** → PASS.
- [ ] **Step 6: Commit** `feat(tracking): points d'accès des déclarations`.

### Task 10: Décision admin sur le statut du colis

**Files:**
- Modify: `admin/AdminDisputesController.java`
- Create: `admin/dto/AdminParcelDecisionRequest.java`, `admin/events/AdminParcelDecisionEvent.java`, `tracking/declaration/AdminParcelDecisionListener.java`
- Test: `admin/AdminParcelDecisionIT.java`, `tracking/declaration/AdminParcelDecisionListenerTest.java`

**Interfaces:**
- Produces:
  - `POST /admin/disputes/{id}/parcel-decision`, `@PreAuthorize("hasAuthority('DISPUTE_RESOLVE')")` (même droit que `/resolve`), body `AdminParcelDecisionRequest(@NotNull String decision /*HANDED_OVER|DELIVERED|NOT_HANDED_OVER*/, @Size(max=1000) String note)`.
  - Refus : 409 `dispute-not-open`, 422 `parcel-decision-not-allowed` (type hors `DisputeTypes.allowsParcelDecision`), 422 `parcel-decision-incompatible` (ex. `DELIVERED` sur un colis `ACCEPTED`).
  - `record AdminParcelDecisionEvent(UUID disputeId, UUID bidId, String decision, UUID adminId)` publié **synchrone** (`@EventListener` dans la même transaction) ; `AdminParcelDecisionListener` (tracking) : `HANDED_OVER` → `markHandedOver(method=DECLARATION, auditSource="ADMIN")` ; `DELIVERED` → `markDelivered(..., "DELIVERY_CONFIRMED_BY_ADMIN")` ; déclaration ouverte → `CONFIRMED`.
  - `NOT_HANDED_OVER` → `AdminBidCancellationService.cancel(bidId, adminId, new AdminBidCancelRequest(<raison existante la plus proche, à choisir dans AdminBidCancelReason>, note))`.
  - Puis litige `RESOLVED`, `resolutionType` = `PARCEL_HANDED_OVER` | `PARCEL_DELIVERED` | `PARCEL_NOT_HANDED_OVER`, audit `DISPUTE_PARCEL_DECISION`, `DisputeResolvedEvent`.

- [ ] **Step 1: Write the failing tests**:
  - `handedOver_onHandoverUnconfirmed_bidHandedOver_codeGenerated_disputeResolved()`
  - `delivered_onDeliveryDeniedContested_completed_deliveryConfirmedEvent()`
  - `notHandedOver_cancelsAndRefunds_viaAdminBidCancellation()`
  - `decisionOnSenderNoShowContested_isNotAllowed()`
  - `decisionWithoutAuthority_returns403()`
  - `deliveredOnAcceptedBid_isIncompatible()`
- [ ] **Step 2: Run** `./mvnw test -Dtest='AdminParcelDecisionIT,AdminParcelDecisionListenerTest'` → FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4: Run** → PASS.
- [ ] **Step 5: Commit** `feat(admin): trancher le statut du colis d'un litige`.

### Task 11: Fiches de l'assistant, vérification finale, PR

**Files:**
- Create: `src/main/resources/assistant/kb/fr/confirmer-remise-livraison.md`, `…/kb/en/confirmer-remise-livraison.md` (même `id`)
- Modify (FR + EN) : `remise-colis.md`, `livraison-confirmee.md`, `no-show.md`, `ouvrir-litige.md`
- Test: les tests existants de la base de connaissances (liste blanche des routes) restent verts

- [ ] **Step 1: Write the fiches** — contenu : la question 2 h avant la date limite, la fenêtre obligatoire, « J'ai tout reçu », photo facultative, « Pas reçu » ouvre un litige, livraison validée à 48 h, plus d'annulation automatique (l'équipe tranche). Routes : uniquement des chemins déjà présents dans `dony_app/lib/app/router.dart` sur origin/main (`/envois` etc.).
- [ ] **Step 2: Run** `./mvnw test -Dtest='*KnowledgeBase*'` → PASS.
- [ ] **Step 3: Run** `./mvnw test jacoco:report` → 0 rouge ; ouvrir `target/site/jacoco/index.html` : couverture du package `tracking.declaration` ≥ 90 %, globale non dégradée.
- [ ] **Step 4: Revérifier** le numéro de migration contre `origin/main` (`git ls-tree --name-only origin/main src/main/resources/db/migration/ | tail -3`) ; renommer si collision.
- [ ] **Step 5: Commit** `docs(assistant): fiches confirmation remise et livraison`, push, PR `feat: remise et livraison confirmées (back)` avec : lien spec, drapeau éteint par défaut, variables à allumer (`HANDOVER_DECLARATIONS_ENABLED` en staging), ordre de fusion back → admin → app.
