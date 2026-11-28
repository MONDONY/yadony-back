# Société et porteurs — Plan d'implémentation (BACK)

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Une société (GP Pro avec raison sociale + pays) invite des voyageurs, leur associe des trajets comme porteurs qui scannent à sa place, pendant que les particuliers sont plafonnés à 3 trajets par semaine et que le justificatif de société est exigé avant le premier versement.

**Architecture:** `announcements.traveler_id` reste le créateur et le bénéficiaire du paiement (547 usages, on n'y touche pas). On ajoute `announcements.carrier_id` (porteur facultatif) lu seulement par le suivi QR, l'affichage et le plafond. Un nouveau paquet `company/` porte l'équipe (« Mes voyageurs ») et l'affectation. Le justificatif se branche sur `PayoutHoldPolicy` (nouveau motif de gel), le seul point que consultent tous les chemins de versement.

**Tech Stack:** Spring Boot 3.4 / Java 21, PostgreSQL 16 + Flyway, JUnit 5 + Mockito + MockMvc, `YadonyBusinessException.localized`, `AuditService`, `NotificationDispatcher`.

**Spec:** `docs/superpowers/specs/2026-11-28-societe-voyageurs-rattaches-design.md` (à lire en entier avant la tâche 1).

**Périmètre :** ce plan = BACK seulement (lots 1 à 3 du spec). Plans séparés à écrire après : APP (Flutter), ADMIN (Nuxt). PR jumelles : ce plan = PR(s) back fusionnées d'abord ; l'app et l'admin tolèrent l'ancien contrat (champs facultatifs).

## Global Constraints

- Un compte = une personne ; **créateur du trajet = bénéficiaire du paiement = la société**. Le porteur ne touche jamais d'argent via Yadony.
- **Plafond des non-sociétés : 3 trajets par semaine** (`yadony.weekly-cap.limit=3`), semaine **lundi→dimanche, Europe/Paris**, comptée sur **`announcements.departure_date`**, trajets créés ET trajets où la personne est porteur (`carrier_id`). Multi-étapes : une étape = un trajet.
- Plafond actif seulement après `yadony.weekly-cap.effective-from` (date) et si `yadony.weekly-cap.enabled=true` (faux par défaut). Jamais rétroactif : trajets déjà publiés, réservés ou payés intacts.
- **« Société »** = `gpPro == true` ET raison sociale non vide ET pays non vide. **Le numéro d'entreprise est facultatif** et ne bloque ni demande, ni publication, ni invitation.
- Justificatif de société : **au moins un** parmi numéro d'entreprise ou document (partout, France comme étranger), exigé **avant le premier versement** ; refus admin → nouvelle demande immédiate ; versement bloqué tant que non accepté.
- Sans porteur : trajet réservable ; **48 h avant le départ la société devient le voyageur** (aucune annulation, aucun remboursement).
- Porteur : membre `ACCEPTED` de la société créatrice, KYC `VERIFIED` (vérifié à l'association ET à chaque scan), jamais de numéro de téléphone dans ses DTO.
- Règles du dépôt : migrations Flyway **V(n+1) seulement** (prendre le prochain numéro libre sur `origin/main` au moment de créer la branche, pas avant ; V403 est la dernière au 28/11), soft delete (`@Where deleted_at IS NULL`, jamais de DELETE physique), erreurs RFC 7807 via `YadonyBusinessException.localized(HttpStatus, code, messageKey, args...)` + clés dans les deux bundles de messages à côté de `problem.gp-pro-pending`, `audit_log` pour toute action significative, paquets couplés par événements Spring uniquement (jamais d'injection de service entre paquets ; lire un repository d'un autre paquet est toléré comme le fait `PublishingEligibilityService`), `@PreAuthorize` sur tout endpoint admin, secrets/numéros chiffrés (`EncryptedStringConverter`), numéros jamais dans un journal, un audit ou un message d'erreur.
- Aucune ligne `Co-Authored-By` dans les commits. Jamais de commit sur `main`. Pas de `-DskipTests`. Couverture globale ≥ 90 %, nouveaux paquets ≥ 90 %.
- Après tout test Java : `./mvnw test -Dtest=<Classe>` ; suite complète avant chaque PR : `./mvnw test`. Un seul `mvnw` à la fois.

## Review Focus

Chaque ligne a son test dans la tâche indiquée.

1. Un membre retiré (ou KYC invalide) qui porte déjà un colis **remis** doit pouvoir scanner la livraison ; le retrait ne l'orpheline pas (T4, T5).
2. Limite de semaine : trajet partant dimanche 23:30 Paris ne bascule pas dans la semaine suivante à cause d'UTC ; lundi 00:00 Paris est dans la nouvelle semaine (T6).
3. Deux affectations simultanées ne poussent pas un voyageur à 4 dans la semaine (verrou de ligne utilisateur) (T6).
4. Auto-invitation, double invitation, pseudo inconnu, invitation par un non-société : refus clairs, sans révéler d'information sur le compte (T2).
5. Justificatif vide (ni numéro ni document) → 422 ; un ancien GP Pro validé avec numéro n'est ni gelé ni redemandé (T7).

---

## File Structure

- Create `company/` (nouveau paquet) : `CompanyPolicy`, `CompanyMemberEntity`, `CompanyMemberStatus`, `CompanyMemberRepository`, `CompanyMemberService`, `CompanyMemberController`, `CarrierAssignmentService`, `CarrierController`, `CarrierDeadlineScheduler`, événements, `dto/`.
- Create `travelerstatus/WeeklyTripCapService` (même paquet que la limite mensuelle).
- Create `gppro/CompanyProof*` (entité, repository, service, controller, admin) : le justificatif vit avec GP Pro.
- Modify `gppro/GpProApplicationService` (numéro facultatif), `matching/AnnouncementEntity` + `AnnouncementRepository` (carrier), `tracking/TrackingService` (accès), `travelerstatus/PublishingEligibilityService` + `PublishingLimitGate` (semaine), `payments/hold/PayoutHoldReason` + `PayoutHoldEventListener` (nouveau gel).
- Create `src/main/resources/assistant/kb/{fr,en}/societe-voyageurs.md` et modifier `gp-pro.md` (fr + en).
- Tests : miroir des paquets sous `src/test/java/com/yadony/api/`.

---

### Task 0: Worktree, branche, drapeaux

**Files:**
- Create: worktree `dony-back/.claude/worktrees/societe-porteurs`, branche `feature/societe-porteurs` depuis `origin/main` à jour
- Modify: `src/main/resources/application.yml`, `application-test.yml`
- Copy: le spec et ce plan dans `docs/superpowers/{specs,plans}/` du worktree

- [ ] **Step 1: Créer le worktree** : `git fetch origin && git worktree add .claude/worktrees/societe-porteurs -b feature/societe-porteurs origin/main`. Copier les deux documents, `git add docs && git commit -m "docs: design et plan société et porteurs"`.
- [ ] **Step 2: Propriétés** `yadony.weekly-cap.enabled` (false), `yadony.weekly-cap.limit` (3), `yadony.weekly-cap.effective-from` (vide = jamais), `yadony.company.carrier-deadline-hours` (48), `yadony.company.proof-reminder-days` (7), liées par un `@ConfigurationProperties(prefix = "yadony")` sous-classe `CompanyProperties` / `WeeklyCapProperties` dans leurs paquets. Même valeurs dans `application-test.yml` avec `weekly-cap.enabled=true`, `effective-from=2000-01-01` pour les tests d'intégration.
- [ ] **Step 3: Vérifier** que `./mvnw test -Dtest=PublishingEligibilityServiceTest` passe encore (aucun comportement changé), puis commit `chore: drapeaux société et plafond hebdomadaire`.

---

### Task 1: « Société » et numéro d'entreprise facultatif

**Files:**
- Create: `company/CompanyPolicy.java`
- Modify: `gppro/GpProApplicationService.java` (validation autour de la ligne 291), `gppro/dto/GpProApplyRequest.java` (Javadoc), `gppro/GpProApplicationEntity.java` (`hasBusinessDetails`)
- Test: `company/CompanyPolicyTest.java`, `gppro/GpProApplicationServiceTest.java`

**Interfaces:**
- Produces: `CompanyPolicy#isCompany(UserEntity): boolean` ; `CompanyPolicy#isCompany(UUID): boolean` ; `CompanyPolicy#hasProof(UserEntity): boolean` (provisoire : vrai si `businessRegistrationNumber` non vide ; étendu en T7).
- Règle de demande : `commercialName` et `businessCountry` vont ensemble (les deux ou aucun, sinon `gp-pro-business-incomplete`) ; `businessRegistrationNumber` n'est plus jamais requis.

- [ ] **Step 1: Tests** `CompanyPolicyTest` : `gpPro_with_name_and_country_is_company`, `gpPro_without_number_is_company`, `gpPro_without_name_is_not_company`, `not_gpPro_with_business_data_is_not_company`. `GpProApplicationServiceTest` : `apply_with_name_and_country_without_number_is_accepted`, `apply_with_number_only_is_rejected_business_incomplete`, `apply_with_country_only_is_rejected_business_incomplete`, `apply_without_any_business_data_keeps_old_behaviour`.
- [ ] **Step 2: Run** `./mvnw test -Dtest='CompanyPolicyTest,GpProApplicationServiceTest'` → FAIL.
- [ ] **Step 3: Implémenter** `CompanyPolicy` (`@Component`, lit `UserEntity.isGpPro()`, `getBusinessName()`, `getBusinessCountry()` ; `isCompany(UUID)` passe par `UserRepository.findById`) ; assouplir la validation ; renommer `hasBusinessDetails()` en `hasCompanyIdentity()` (nom + pays) et corriger ses appelants (compilateur).
- [ ] **Step 4: Run** mêmes tests → PASS, puis `./mvnw test -Dtest='GpPro*'` (régression des parcours GP Pro existants).
- [ ] **Step 5: Commit** `feat(company): société = GP Pro avec raison sociale et pays, numéro facultatif`.

---

### Task 2: Équipe « Mes voyageurs » (invitation par pseudo)

**Files:**
- Create: `company/CompanyMemberEntity.java` (table `company_members` : `company_id`, `member_id`, `status`, `invited_at`, `responded_at`, extends `BaseEntity`), `CompanyMemberStatus` (`INVITED, ACCEPTED, REFUSED, REMOVED, LEFT`), `CompanyMemberRepository`, `CompanyMemberService`, `CompanyMemberController`, `events/CompanyMemberRemovedEvent`, `dto/{InviteRequest,CompanyMemberResponse,InvitationResponse}`
- Create: migration `V<n+1>__company_members.sql` (index unique partiel `(company_id, member_id) WHERE deleted_at IS NULL AND status IN ('INVITED','ACCEPTED')`)
- Test: `company/CompanyMemberServiceTest`, `company/CompanyMemberControllerIntegrationTest`

**Interfaces:**
- Consumes: `CompanyPolicy#isCompany(UUID)` (T1) ; `UserRepository#findByUsernameIgnoreCase(String)` ; `NotificationDispatcher#notifyUser(UUID, String, String, Map<String,String>)` ; `AuditService#log`.
- Produces: `CompanyMemberService#invite(UUID companyId, String username): CompanyMemberResponse` ; `#respond(UUID memberId, UUID linkId, boolean accept)` ; `#remove(UUID companyId, UUID linkId)` ; `#leave(UUID memberId, UUID linkId)` ; `#isAcceptedMember(UUID companyId, UUID memberId): boolean` ; `#listForCompany(UUID)` ; `#invitationsFor(UUID)`. Événement `CompanyMemberRemovedEvent(UUID companyId, UUID memberId)`.
- Endpoints : `GET /company/members`, `POST /company/members` `{username}` (société), `DELETE /company/members/{linkId}` ; `GET /company/invitations`, `POST /company/invitations/{linkId}/accept|refuse`, `POST /company/memberships/{linkId}/leave` (voyageur).

- [ ] **Step 1: Tests service** : `invite_by_username_creates_invited_link_and_notifies_member`, `invite_self_is_rejected_422`, `invite_by_non_company_is_403`, `invite_unknown_username_is_404_generic`, `invite_twice_is_409_company-member-exists`, `invite_after_refusal_creates_new_invitation`, `accept_makes_member_accepted`, `accept_by_other_user_is_403`, `remove_sets_REMOVED_and_publishes_event`, `leave_sets_LEFT_and_publishes_event`, `a_traveler_can_belong_to_two_companies`. Test contrôleur : 401 sans jeton, 403 pour un non-société sur `POST /company/members`, 200 liste.
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implémenter** entité, repository (`findByCompanyIdAndStatusIn`, `findByMemberIdAndStatus`, `existsByCompanyIdAndMemberIdAndStatus`), service (audit `COMPANY_MEMBER_INVITED|ACCEPTED|REFUSED|REMOVED|LEFT`, notification au voyageur à l'invitation et à la société à la réponse), contrôleur avec `@PreAuthorize("hasRole('TRAVELER')")`. Le 404 de pseudo inconnu réutilise le message générique des autres recherches par identifiant.
- [ ] **Step 4: Run** → PASS (migration appliquée sur base vide).
- [ ] **Step 5: Commit** `feat(company): équipe « Mes voyageurs » avec invitation par pseudo`.

---

### Task 3: Porteur sur le trajet (affectation)

**Files:**
- Create: migration `V<n+2>__announcement_carrier.sql` (`announcements.carrier_id uuid NULL REFERENCES users(id)`, `carrier_reminder_stage smallint NOT NULL DEFAULT 0`), `company/CarrierAssignmentService`, `company/CarrierController`, `events/CarrierAssignedEvent`, `events/CarrierRemovedEvent`, `dto/CarrierAssignmentRequest`, `dto/CarrierView`, `dto/AssignedTripResponse`
- Modify: `matching/AnnouncementEntity` (`carrierId`, `carrierReminderStage`, `UUID effectiveCarrierId()` = `carrierId` sinon `travelerId`), `matching/AnnouncementRepository` (`assignCarrier`, `countRemittedBids`), la requête de création d'annonce (champ facultatif `carrierId`) et les DTO de détail et de recherche (`AnnouncementSearchMapper`) : `carrier: CarrierView(UUID id, String username, String displayName)` et `carrierState` ∈ `ASSIGNED | PENDING | COMPANY_FALLBACK`
- Test: `company/CarrierAssignmentServiceTest`, `company/CarrierControllerIntegrationTest`

**Interfaces:**
- Consumes: `CompanyPolicy#isCompany(UUID)`, `CompanyMemberService#isAcceptedMember`, `UserEntity#getKycStatus()` (`KycStatus.VERIFIED`).
- Produces: `CarrierAssignmentService#assign(UUID announcementId, UUID companyUserId, UUID carrierIdOrNull): void` (null = retirer) ; `#assignOnCreate(AnnouncementEntity created, UUID carrierId)` ; `#detachFromUpcoming(UUID companyId, UUID memberId)` (détache seulement les trajets de la société **sans remise scannée et non partis**). Endpoint `PUT /announcements/{id}/carrier` `{carrierId|null}` ; `GET /me/carrier-assignments` (trajets assignés au porteur, sans téléphone).
- Erreurs 403/409/422 : `not-a-company`, `carrier-not-member`, `carrier-kyc-required`, `trip-already-started`, `carrier-locked-parcel-remitted`.

- [ ] **Step 1: Tests** : `assign_member_with_verified_kyc_sets_carrier_and_notifies`, `assign_non_member_is_rejected`, `assign_member_without_verified_kyc_is_422`, `assign_after_departure_is_409`, `change_or_remove_after_a_remittance_scanned_is_409`, `remove_before_remittance_clears_carrier`, `non_creator_cannot_assign_403`, `effectiveCarrierId_falls_back_to_creator`, `member_removed_event_detaches_only_trips_without_remittance` (le trajet avec colis remis garde son `carrier_id`), `assigned_trips_dto_has_no_phone_number`.
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implémenter**. Verrou : `UserRepository#findByIdForUpdate` sur la société avant de modifier ; `@TransactionalEventListener(AFTER_COMMIT)` sur `CompanyMemberRemovedEvent` appelle `detachFromUpcoming`. « Remise scannée » = au moins un `tracking_events` de type `DEPART` sur un bid de l'annonce (réutiliser l'existant `findFirstByBidIdAndEventTypeOrderByScannedAtAsc`). Audit `CARRIER_ASSIGNED|CARRIER_REMOVED`.
- [ ] **Step 4: Run** → PASS.
- [ ] **Step 5: Commit** `feat(company): porteur facultatif sur un trajet de société`.

---

### Task 4: Accès des scans pour le porteur

**Files:**
- Modify: `tracking/TrackingService.java` aux contrôles « voyageur de l'annonce » (lecture ~213 et ~558, scans ~325 et ~537, relecture du DEPART)
- Create: `tracking/TrackingActors.java` (petit helper du paquet)
- Test: `tracking/TrackingServiceTest` (compléter), `tracking/TrackingControllerIntegrationTest`

**Interfaces:**
- Produces: `TrackingActors#canScan(AnnouncementEntity a, UserEntity user): boolean` = `user.id == a.travelerId` (si `carrierId == null`) ; sinon `user.id == a.carrierId` OU `user.id == a.travelerId` seulement si aucun porteur n'est assigné. Le créateur **perd** le droit de scanner quand un porteur est assigné (une seule personne scanne), sauf lecture. `TrackingActors#canRead(a, user)` = créateur OU porteur.
- Erreur : `carrier-kyc-required` (403) si le porteur n'a plus un KYC `VERIFIED` au moment du scan.

- [ ] **Step 1: Tests** : `creator_can_scan_when_no_carrier`, `carrier_can_scan_pickup_and_delivery`, `creator_cannot_scan_when_carrier_assigned`, `stranger_cannot_scan_403`, `carrier_with_revoked_kyc_gets_403_carrier-kyc-required`, `carrier_and_creator_can_read_tracking`, `scan_by_carrier_is_audited_with_carrier_as_actor`, `removed_member_keeps_scan_right_on_trip_with_remitted_parcel` (T3 a laissé `carrier_id`), `creator_scans_after_48h_fallback` (carrier null → créateur).
- [ ] **Step 2: Run** `./mvnw test -Dtest='TrackingServiceTest,TrackingControllerIntegrationTest'` → FAIL.
- [ ] **Step 3: Implémenter** : remplacer les quatre comparaisons `announcement.getTravelerId().equals(...)` par `TrackingActors`. Ne pas toucher aux autres usages de `getTravelerId()` (paiement, négociation, annulation).
- [ ] **Step 4: Run** ces tests + `./mvnw test -Dtest='*Tracking*,*Delivery*'` → PASS.
- [ ] **Step 5: Commit** `feat(tracking): le porteur scanne à la place du créateur`.

---

### Task 5: Échéance 48 h, rappels et KYC invalide

**Files:**
- Create: `company/CarrierDeadlineScheduler.java`, `company/CarrierKycListener.java`
- Modify: `matching/AnnouncementRepository` (`findCompanyTripsWithoutCarrierDepartingBetween`)
- Test: `company/CarrierDeadlineSchedulerTest`, `company/CarrierKycListenerTest`

**Interfaces:**
- Consumes: `AnnouncementEntity#carrierReminderStage` (0 aucun, 1 rappel envoyé à ≤ 72 h, 2 repli annoncé à ≤ 48 h) ; l'événement de KYC retiré déjà écouté par `PayoutHoldEventListener` (trouver son nom dans ce fichier).
- Produces: `CarrierDeadlineScheduler#run(Instant now)` (horaire, idempotent) ; `carrierState` calculé = `ASSIGNED` si `carrierId`, `COMPANY_FALLBACK` si `carrierId` nul et départ ≤ 48 h, sinon `PENDING`.

- [ ] **Step 1: Tests** : `reminds_company_once_at_72h_without_carrier`, `at_48h_notifies_company_it_is_the_traveler_and_sets_stage_2`, `run_twice_sends_nothing_new` (idempotence), `no_cancellation_no_refund_at_deadline`, `skips_trips_with_carrier`, `kyc_revoked_detaches_carrier_from_trips_without_remittance_and_notifies_company`, `kyc_revoked_keeps_carrier_on_trip_with_remitted_parcel`.
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implémenter** (`@Scheduled(cron = "0 5 * * * *")`, transaction par ligne, `carrier_reminder_stage` mis à jour dans la même transaction que la notification). Le listener KYC appelle `CarrierAssignmentService#detachFromUpcoming` pour chaque société liée au voyageur.
- [ ] **Step 4: Run** → PASS.
- [ ] **Step 5: Commit** `feat(company): rappels et repli sur la société 48 h avant le départ`.

---

### Task 6: Plafond de 3 trajets par semaine

**Files:**
- Create: `travelerstatus/WeeklyTripCapService.java`
- Modify: `matching/AnnouncementRepository` (`countCreatedOrCarriedByDepartureDate`), `travelerstatus/PublishingEligibilityService` + `PublishingLimitGate` (nouveau motif `WEEKLY_LIMIT_REACHED`, code `weekly-limit-reached`, champs facultatifs ajoutés en fin de `PublishingEligibilityResponse` : `weeklyLimit`, `weeklyUsed`, `weeklyResetsOn`), `company/CarrierAssignmentService` (appel avant d'affecter)
- Test: `travelerstatus/WeeklyTripCapServiceTest`, `PublishingEligibilityServiceTest`, `company/CarrierAssignmentServiceTest`

**Interfaces:**
- Produces: `WeeklyTripCapService#assertCanTake(UserEntity user, List<LocalDate> departureDates): void` (403 `weekly-limit-reached` avec la limite et la date de remise à zéro) ; `#usedInWeekOf(UUID userId, LocalDate day): int`. **Remplacer** les surcharges `PublishingLimitGate#assertCanPublish(UserEntity)` et `(UserEntity, int)` par `assertCanPublish(UserEntity user, List<LocalDate> departureDates)` : le compilateur force chaque appelant (`git grep assertCanPublish`) à passer ses dates. Pas de brouillons.
- Règles : une société n'est jamais plafonnée sur ses propres trajets ; un non-société l'est sur créés + portés ; si la limite mensuelle admin existe aussi, la plus restrictive gagne et le message nomme laquelle bloque (`monthly-limit-reached` ou `weekly-limit-reached`).

- [ ] **Step 1: Tests** : `fourth_trip_in_same_week_is_refused`, `company_creator_is_exempt`, `carried_trips_count_for_the_carrier`, `week_boundary_sunday_2330_paris_stays_in_that_week`, `monday_0000_paris_starts_new_week`, `disabled_flag_allows_everything`, `before_effective_from_allows_everything`, `trips_already_published_are_never_affected`, `concurrent_assignments_cannot_exceed_three` (deux threads, verrou `findByIdForUpdate`), `monthly_and_weekly_most_restrictive_wins_and_names_the_limit`, `assigning_fourth_carried_trip_is_refused_403`, `removed_carrier_frees_a_slot`.
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implémenter** (bornes de semaine en `ZoneId.of("Europe/Paris")` sur `LocalDate` de `departure_date` ; même prédicat de statut que `countPublishedInPeriod`).
- [ ] **Step 4: Run** `./mvnw test -Dtest='WeeklyTripCap*,PublishingEligibility*,CarrierAssignment*,AnnouncementService*'` → PASS.
- [ ] **Step 5: Commit** `feat(travelerstatus): plafond de 3 trajets par semaine, créés et portés`.

---

### Task 7: Justificatif de société avant le premier versement

**Files:**
- Create: migration `V<n+3>__company_proofs.sql`, `gppro/CompanyProofEntity` (`user_id`, `business_registration_number` chiffré nullable, `status` `PENDING|ACCEPTED|REFUSED`, `decided_by`, `decided_at`, `decision_reason`, `last_reminder_at`), `CompanyProofStatus`, `CompanyProofRepository`, `CompanyProofService`, `CompanyProofController`, `AdminCompanyProofController`, `CompanyProofReminderScheduler`, `events/{CompanyProofAcceptedEvent,CompanyStatusGrantedEvent}`
- Modify: `gppro/GpProDocumentType` (+ `COMPANY_PROOF`), `gppro/dto/GpProStatusResponse` (+ `companyProofState`: `NONE|PENDING|ACCEPTED|REFUSED|NOT_REQUIRED`), `gppro/dto/AdminGpProApplicationDetail` (+ `companyWithoutNumber`), `payments/hold/PayoutHoldReason` (+ `COMPANY_PROOF_MISSING` en dernier ; vérifier si une contrainte CHECK SQL sur `reason` existe et la corriger dans la migration), `payments/hold/PayoutHoldEventListener`, `company/CompanyPolicy#hasProof` (accepté, **ou** ancien GP Pro validé ayant un numéro : jamais gelé ni redemandé)
- Test: `gppro/CompanyProofServiceTest`, `gppro/AdminCompanyProofControllerIntegrationTest`, `payments/hold/CompanyProofHoldTest`, `gppro/CompanyProofReminderSchedulerTest`

**Interfaces:**
- Produces: `CompanyProofService#submit(String firebaseUid, CompanyProofRequest r): GpProStatusResponse` avec `CompanyProofRequest(@Pattern(...même regex que GpProApplyRequest) String businessRegistrationNumber, @Size(max = 4) List<UUID> documentIds)` ; 422 `company-proof-empty` si ni numéro ni document ; `#accept(UUID proofId, UUID adminId)`, `#refuse(UUID proofId, UUID adminId, String reason)` ; `#remindNow(UUID userId, UUID adminId)`.
- Endpoints : `POST /gp-pro/company-proof` ; admin (`@PreAuthorize`, permission existante `GP_PRO_REVIEW`, ne pas créer de permission : sentinelles `AdminPermissionsLot*Test`) : `GET /admin/gp-pro/company-proofs?status=PENDING`, `POST /admin/gp-pro/company-proofs/{id}/decision` `{accept, reason}`, `POST /admin/gp-pro/company-proofs/remind/{userId}`.
- Gel : `CompanyStatusGrantedEvent(userId)` (publié quand un GP Pro validé devient société sans `hasProof`) → `PayoutHoldService#hold(userId, COMPANY_PROOF_MISSING, null)` ; `CompanyProofAcceptedEvent` → `release(...)`. Rien ne repart seul à la levée (alerte admin déjà gérée par `PayoutHoldService#release`).

- [ ] **Step 1: Tests** : `submit_with_number_only_creates_pending`, `submit_with_documents_only_creates_pending`, `submit_with_both_creates_pending`, `submit_with_neither_is_422_company-proof-empty`, `refusal_allows_immediate_new_submission`, `accept_releases_hold_and_notifies`, `grandfathered_gp_pro_with_number_has_proof_and_is_never_held`, `new_company_without_proof_gets_COMPANY_PROOF_MISSING_hold_and_first_delivery_payout_is_held` (via `PayoutHoldPolicy#isHeld`), `non_admin_gets_403_on_admin_endpoints`, `number_never_appears_in_audit_payload_or_logs`, `weekly_reminder_sent_once_per_7_days` (idempotent), `cash_delivery_confirmed_sends_one_proof_reminder_to_company_without_proof`, `admin_remind_now_notifies_user`, `application_detail_flags_company_without_number`.
- [ ] **Step 2: Run** → FAIL.
- [ ] **Step 3: Implémenter**. Documents : téléversement par le contrôleur existant avec `COMPANY_PROOF`, rattachement sur le modèle de `GpProApplicationService#attachDocuments` ; le nettoyage planifié existant supprime les fichiers après la décision, on **conserve** le numéro chiffré et la décision. Cash : écouter `DeliveryConfirmedEvent`, repérer un paiement liquide comme le fait `CashCommissionService`, dédoublonner via `last_reminder_at`.
- [ ] **Step 4: Run** `./mvnw test -Dtest='CompanyProof*,AdminCompanyProof*,*PayoutHold*,AdminPermissions*'` → PASS.
- [ ] **Step 5: Commit** `feat(gppro): justificatif de société exigé avant le premier versement`.

---

### Task 8: Société qui perd le statut GP Pro

**Files:**
- Modify: le point où `gpPro` repasse à `false` (révocation admin, `resign`), `gppro/GpProLifecycleListener`
- Create: `company/events/CompanyStatusLostEvent`, `company/CompanyStatusLostListener`
- Test: `company/CompanyStatusLostListenerTest`

**Interfaces:** `CompanyStatusLostEvent(UUID companyId)` publié au retrait du badge.

- [ ] **Step 1: Tests** : `members_are_kept_as_dormant_links` (aucune écriture sur `company_members`), `ongoing_trips_keep_their_carrier_and_complete`, `company_and_active_carriers_are_notified`, `new_trips_are_capped_again` (via T6), `inviting_or_assigning_is_refused_after_loss` (via `CompanyPolicy`).
- [ ] **Step 2: Run** → FAIL. **Step 3: Implémenter** l'événement et le listener (notification + audit `COMPANY_STATUS_LOST`). **Step 4: Run** → PASS.
- [ ] **Step 5: Commit** `feat(company): perte du statut société sans casser les trajets en cours`.

---

### Task 9: Fiches de l'assistant, documentation, passe finale

**Files:**
- Create: `src/main/resources/assistant/kb/fr/societe-voyageurs.md`, `.../en/societe-voyageurs.md` (même `id`)
- Modify: `kb/{fr,en}/gp-pro.md` (société, numéro facultatif, justificatif avant le premier versement, plafond de 3 par semaine pour les particuliers)
- Create: `docs/stories-done/story-societe-porteurs-back.md` (modèle du CLAUDE.md du dépôt)

- [ ] **Step 1: Fiches** : dire la réalité du code (invitation par pseudo, acceptation, association libre jusqu'au départ, repli sur la société à 48 h, justificatif avant premier versement, plafond de 3). **Sans** `routes:` (les écrans n'existent pas encore ; le plan APP les ajoutera avec leurs chemins GoRouter). Garder chaque corps sous 1 900 caractères (une fiche à plus de 2 000 a déjà empêché le démarrage du back), lancer le test de la base de connaissances.
- [ ] **Step 2: Suite complète** : `./mvnw test jacoco:report` → 0 rouge, couverture ≥ 90 % (global et paquets `company`, `gppro`, `travelerstatus`) ; noter le pourcentage dans la story. Le test instable connu `StripeOutsideTransactionIT` : relancer une fois s'il échoue seul.
- [ ] **Step 3: Story** `docs/stories-done/...` + commit `docs: fiches assistant et story société et porteurs`.
- [ ] **Step 4: PR back** `gh pr create --repo MONDONY/yadony-back` (titre FR, corps sans `Co-Authored-By`), noter dans la description : drapeaux éteints par défaut, ordre de mise en prod (back, puis admin, puis app), migrations additives. Fusion seulement CI entièrement verte (relire `statusCheckRollup` en JSON). Puis nettoyer le worktree après fusion (règle du dépôt).

---

## Self-review

- **Couverture du spec :** société + numéro facultatif (T1) ; équipe et invitation par pseudo (T2) ; porteur à côté, association jusqu'au départ, retrait, figé après remise (T3) ; scans par le porteur, KYC à chaque scan (T4) ; repli 48 h et KYC invalide (T5) ; plafond hebdomadaire sur date de départ, créés + portés, jamais rétroactif (T6) ; justificatif au moins un des deux, gel avant versement, rappels hebdomadaire, liquide, admin, point d'attention (T7) ; perte du statut (T8) ; fiches et doc (T9). Hors de ce plan, par construction : écrans app (« Mes voyageurs », association, « mes trajets assignés », affichage expéditeur) et écrans admin (liste des sociétés, revue des justificatifs) = plans APP et ADMIN.
- **Cohérence des noms :** `CompanyPolicy#isCompany/hasProof`, `CompanyMemberService#isAcceptedMember`, `CarrierAssignmentService#assign/detachFromUpcoming`, `AnnouncementEntity#effectiveCarrierId`, `WeeklyTripCapService#assertCanTake`, `TrackingActors#canScan/canRead`, `PayoutHoldReason.COMPANY_PROOF_MISSING` sont utilisés tels quels dans toutes les tâches.
- **Point que le constructeur doit confirmer au début de T3/T7 (non devinable ici) :** le nom exact du DTO de requête de création d'annonce, de l'événement « KYC retiré » écouté par `PayoutHoldEventListener`, et la présence d'une contrainte CHECK sur `payout_holds.reason`.
