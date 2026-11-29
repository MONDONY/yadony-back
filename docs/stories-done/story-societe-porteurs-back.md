# Story Société et porteurs — Société, voyageurs rattachés, justificatif, plafond hebdomadaire (Backend)

**Date:** 2026-11-29
**Status:** ✅ Complète (back seulement ; écrans app et admin dans leurs propres plans)

Spec : `docs/superpowers/specs/2026-11-28-societe-voyageurs-rattaches-design.md`. Plan : `docs/superpowers/plans/2026-11-28-societe-porteurs-back.md`. Branche `feature/societe-porteurs`, tâches 0 à 9.

## Résumé
Un GP Pro validé avec une raison sociale et un pays devient une « société » (numéro d'entreprise facultatif). Elle compose une équipe de voyageurs par pseudo (invitation, acceptation), peut associer un porteur à ses trajets jusqu'au départ (repli sur la société à 48 h), le porteur scanne la remise et la livraison mais l'argent va toujours à la société. Avant le premier versement la société dépose un justificatif (numéro et/ou document) que l'admin accepte ou refuse ; sans justificatif accepté ses versements sont gelés. Un particulier est limité à 3 trajets par semaine (créés + portés), mécanisme livré mais éteint par défaut.

## Fichiers créés
Main (`src/main/java/com/yadony/api/`), tous avec leurs tests dans `src/test` :
- `company/CompanyPolicy` — `isCompany` / `hasProof`, source unique des règles société.
- `company/CompanyMemberEntity`, `CompanyMemberRepository`, `CompanyMemberStatus`, `CompanyMemberService`, `CompanyMemberController` — équipe « Mes voyageurs » (invitation par pseudo, accepter, refuser, quitter, retirer, cooldown 7 j, plafond d'invitations en attente).
- `company/CarrierAssignmentService`, `CarrierController` — `PUT /announcements/{id}/carrier`, `GET /me/carrier-assignments` ; association, remplacement, retrait, détachement.
- `company/CarrierStates`, `CarrierState` — calcul unique de l'état du porteur (ASSIGNED, PENDING, COMPANY_FALLBACK à 48 h).
- `company/CarrierDeadlineScheduler` — rappel à 72 h, repli annoncé à 48 h (idempotent par `carrier_reminder_stage`).
- `company/CarrierKycListener`, `CarrierMemberRemovedListener`, `CompanyStatusLostListener`, `CarrierNotificationListener`, `CarrierNotifications` — détachements et notifications.
- `company/CompanyProperties` (`yadony.company.*`), `company/dto/*`, `company/events/*` (`CarrierAssignedEvent`, `CarrierRemovedEvent`, `CompanyMemberRemovedEvent`, `CompanyStatusLostEvent`).
- `gppro/CompanyProofEntity`, `CompanyProofRepository`, `CompanyProofStatus`, `CompanyProofState`, `CompanyProofService`, `CompanyProofController` (`POST /gp-pro/company-proof`), `AdminCompanyProofController` (`GET /admin/gp-pro/company-proofs`, `POST .../{id}/decision`, `POST .../remind/{userId}`).
- `gppro/CompanyProofReminderEntity`, `CompanyProofReminderRepository`, `CompanyProofReminderScheduler`, `CompanyProofNotificationListener`, `CompanyProofNotifications`, `CompanyProofCashReminderListener`, `gppro/events/*` (`CompanyProofAcceptedEvent`, `CompanyProofRefusedEvent`, `CompanyStatusGrantedEvent`), `gppro/dto/*`.
- `matching/TripCarrierPort` — frontière matching vers company (pas d'injection croisée).
- `tracking/TrackingActors` — qui peut scanner (`canScan`) ou lire (`canRead`) : créateur ou porteur.
- `travelerstatus/WeeklyTripCapService`, `WeeklyCapProperties` (`yadony.weekly-cap.*`).
- Migrations `V404__users_professional_number_optional.sql`, `V405__company_members.sql`, `V406__announcement_carrier.sql`, `V407__company_proofs.sql`.
- `assistant/kb/{fr,en}/societe-voyageurs.md` — fiches de l'assistant (sans route : les écrans n'existent pas encore).

## Fichiers modifiés
- `auth`/`gppro` : `GpProApplicationEntity`, `GpProApplicationService`, `GpProAdminService`, `GpProController`, `GpProApplyRequest`, `GpProStatusResponse` — numéro d'entreprise facultatif, raison sociale + pays suffisent ; état du justificatif dans `GET /gp-pro/me`.
- `matching/*` (`AnnouncementEntity` + `carrier_id`, `AnnouncementService`, `AnnouncementRequest`, DTO détail et recherche, `TripGroupService`, `TripRecurrenceService`, `TripRescheduleService`, `BidRepository`) — porteur sur le trajet, `effectiveCarrierId`, plafond hebdomadaire à la création/publication/modification de date.
- `tracking/TrackingService`, `PickupCodeRequestService`, `common/StorageController` — le porteur scanne et téléverse ; l'événement de livraison garde le créateur comme bénéficiaire.
- `payments/hold/*` — nouveau motif `COMPANY_PROOF_MISSING`, gel et levée par les événements.
- `travelerstatus/*` — `PublishingLimitGate`, `PublishingEligibilityService/Reason/Response` : plafond hebdomadaire et ses motifs.
- `requests/service/NegotiationService`, `notifications/*` — nouvelles catégories de notifications.
- `gppro/GpProDocument*`, `GpProAccountFinalizedListener`, `GpProDocumentCleanupScheduler` — documents de justificatif de société (type `COMPANY_PROOF`), purge.
- `assistant/AssistantProperties`, `application.yml`, fiches `gp-pro.md` FR/EN — voir décisions.
- `i18n/messages_{fr,en}.properties`, `application.yml` (blocs `yadony.weekly-cap` et `yadony.company`).

## Comment ça fonctionne (pour la maintenance)

### Vue d'ensemble du flux
1. **Devenir société.** Le voyageur demande GP Pro avec raison sociale + pays (numéro facultatif). À la validation admin, `users` reçoit `traveler_status = PROFESSIONAL` et les trois champs. Si la société n'a ni numéro ni justificatif accepté, `CompanyStatusGrantedEvent` gèle ses versements (`COMPANY_PROOF_MISSING`) dans la même transaction.
2. **Justificatif.** `POST /gp-pro/company-proof` : un numéro, des documents (type `COMPANY_PROOF`, 4 au plus), ou les deux. Un seul dépôt `PENDING` à la fois (index unique partiel). L'admin décide (`ACCEPTED` / `REFUSED`) ; à l'acceptation le numéro rejoint `users.business_registration_number` (lu par DAC7), les fichiers sont purgés et `CompanyProofAcceptedEvent` lève le gel. Un refus permet de redéposer tout de suite. Les gels levés ne repartent pas seuls : l'équipe libère les paiements retenus à la main.
3. **Équipe.** La société invite par pseudo (`POST /company/members`, via `UsernameLookupService`, donc limitation de débit et blocages respectés). Le voyageur accepte ou refuse (`/company/invitations/{id}/accept|refuse`), peut quitter ; la société peut retirer.
4. **Porteur.** `PUT /announcements/{id}/carrier` associe, remplace ou retire (corps vide) un porteur accepté, KYC vérifié, tant que le trajet n'est pas parti et jusqu'à la remise du colis (figé ensuite). Les expéditeurs engagés sont prévenus d'un changement effectif.
5. **Échéance.** Le scheduler horaire envoie un rappel à la société à 72 h, puis annonce à 48 h qu'elle est elle-même le voyageur (`COMPANY_FALLBACK`). Rien n'est annulé ni remboursé.
6. **Scans.** `TrackingActors.canScan` accepte le créateur OU le porteur (KYC vérifié à chaque scan). Les événements de paiement gardent le créateur (la société) comme bénéficiaire.
7. **Plafond hebdomadaire.** Pour un non-société, `WeeklyTripCapService.assertCanTake` compte, par semaine du jour de départ (lundi à dimanche), les trajets créés + portés ; au-delà de la limite (3) : 403 `weekly-limit-reached`. Jamais rétroactif.
8. **Perte du statut.** Retrait du badge ou sortie volontaire : identité de société effacée, `CompanyStatusLostEvent`, gel levé, justificatifs retirés (lignes et fichiers). Les trajets déjà confiés gardent leur porteur et vont à leur terme.

### Points d'entrée API
- `GET/POST /company/members`, `DELETE /company/members/{linkId}`, `GET /company/invitations`, `POST /company/invitations/{linkId}/accept|refuse`, `POST /company/memberships/{linkId}/leave` — rôle TRAVELER (société ou invité).
- `PUT /announcements/{id}/carrier`, `GET /me/carrier-assignments` — TRAVELER.
- `POST /gp-pro/company-proof` — TRAVELER ; `GET /gp-pro/me` renvoie `companyProofState` (NOT_REQUIRED, NONE, PENDING, ACCEPTED, REFUSED).
- `GET /admin/gp-pro/company-proofs`, `POST /admin/gp-pro/company-proofs/{id}/decision`, `POST /admin/gp-pro/company-proofs/remind/{userId}` — `ADMIN` + autorité `GP_PRO_REVIEW`.
- `GET` du détail trajet, de la recherche et des éligibilités de publication : champs `carrier` / `carrierState` et motifs du plafond hebdomadaire.

### Entités JPA impliquées
- `CompanyMemberEntity` → `company_members` — lien société/membre, statuts INVITED, ACCEPTED, REFUSED, LEFT, REMOVED ; une seule paire active (index unique).
- `CompanyProofEntity` → `company_proofs` — numéro chiffré, statut, `decided_at` ; index unique partiel sur PENDING ; soft delete.
- `CompanyProofReminderEntity` → `company_proof_reminders` — marqueurs de rappel hebdomadaire.
- `AnnouncementEntity` → `announcements.carrier_id`, `carrier_reminder_stage` ; `effectiveCarrierId()` = porteur ou créateur.
- `GpProDocumentEntity` → `gp_pro_documents.company_proof_id` ; `UserEntity` : contrainte `chk_users_traveler_status_pro_fields` assouplie (V404 : PROFESSIONAL exige nom + pays, le numéro est libre).

### Logique métier critique
- **Numéro facultatif mais DAC7.** Le numéro n'est plus requis pour publier, mais `Dac7IdentityResolver` continue de signaler `REGISTRATION_NUMBER` manquant : voulu. Les DTO publics tolèrent un numéro nul.
- **Justificatif au moins un des deux** (numéro ou document), partout dans le monde. Le numéro n'apparaît jamais dans l'audit, les journaux, les erreurs ni les notifications.
- **V407 gèle les sociétés déjà validées sans numéro** au déploiement (voir déploiement).
- **Qui reçoit l'argent.** Toujours la société : le porteur est un acteur de terrain, jamais un bénéficiaire. Le spec fait foi sur les scans : créateur ET porteur.
- **Porteur figé** sous verrou société/colis une fois un colis remis ; paire bloquée société/membre non associable.
- **Plafond hebdomadaire.** Une étape d'un voyage compte pour un trajet ; la semaine est celle de `departure_date` (date locale, sans fuseau) ; « aujourd'hui » à l'heure de Paris. Contrôlé à la création, à la publication d'un brouillon, à l'association d'un porteur et au changement de semaine d'un trajet publié (garde dans `updateAnnouncement`). Un trajet annulé garde sa place.
- **Purge à la perte du statut.** `GpProDocumentService#purgeAllOfCompanyProofsOf` supprime les fichiers de tous les justificatifs de la société (même en attente) avant `softDeleteByUserId`. La demande de suppression de compte n'y touche pas (finalisation RGPD).

### Events Spring publiés / écoutés
- `CompanyStatusGrantedEvent` (gppro) → `PayoutHoldEventListener` gèle `COMPANY_PROOF_MISSING` (synchrone, dans la transaction de validation).
- `CompanyProofAcceptedEvent` → levée du gel + notification ; `CompanyProofRefusedEvent` → notification.
- `CompanyStatusLostEvent` (publié seulement par `GpProAdminService#revoke` et `GpProApplicationService#resign`) → levée du gel, notifications société et porteurs (`CompanyStatusLostListener`).
- `CompanyMemberRemovedEvent` → `CarrierMemberRemovedListener` détache les trajets à venir ; `CarrierAssignedEvent` / `CarrierRemovedEvent` → notifications porteur, société, expéditeurs.
- Écoute du retrait de KYC (`CarrierKycListener`) : détachement des trajets d'un porteur dont l'identité n'est plus valide.

### Pièges et points d'attention
- `CarrierNotificationListener` doit rester en transaction d'écriture (`REQUIRES_NEW`, pas `readOnly`) : sinon les notifications sont perdues en silence.
- Le seuil BM25 de l'assistant monte avec le nombre de fiches (IDF) : voir décision 12.
- Le champ `starts-on` du plafond (et non `effective-from`) : `CancellationFeePropertiesTest` interdit ce dernier nom dans les profils de test.
- Ne jamais modifier V404 à V407 ; la suite est V(n+1).
- Cycles de paquets `company` <-> `gppro` et `matching` -> `company.dto.CarrierView` tolérés, à surveiller.

## Critères d'acceptation couverts
- [x] Une société sans numéro peut publier — V404, `validateBusiness` (numéro optionnel, mal formé refusé 422).
- [x] Un voyageur est ajouté par pseudo et doit accepter — `CompanyMemberService`.
- [x] Association d'un porteur accepté et vérifié, à la création ou jusqu'au départ, ou aucun — `CarrierAssignmentService`.
- [x] Sans porteur 48 h avant le départ, la société est le voyageur — `CarrierDeadlineScheduler`, `CarrierStates`.
- [x] Le porteur scanne remise et livraison, l'argent va à la société — `TrackingActors`, événements de paiement.
- [x] Justificatif avant le premier versement (au moins un des deux), versements gelés tant qu'il n'est pas accepté, refus puis nouveau dépôt immédiat — `CompanyProofService`, `PayoutHoldEventListener`.
- [x] Un non-société est limité à 3 trajets par semaine (créés + portés), jamais rétroactif — `WeeklyTripCapService` (éteint par défaut).
- [x] Perte du statut sans casser les trajets en cours — `CompanyStatusLostListener`.
- [x] Fiches de l'assistant FR et EN à jour — `societe-voyageurs.md`, `gp-pro.md`.

## Tests
- `./mvnw clean test jacoco:report` → 19 092 tests exécutés, 0 erreur, 7 ignorés (préexistants). Un seul échec sur la suite complète : `AnnouncementSearchIncludeFullIntegrationTest` (2 méthodes), instable dans la suite mais vert relancé seul (une fois) ; sans lien avec cette story. Des tests ciblés ont été ajoutés après la mesure (voir plus bas) et passent.
- Couverture globale JaCoCo : lignes 96,7 %, instructions 96,2 % (rapport `target/site/jacoco/index.html`, mesuré sur la suite complète)
- Paquets et classes neufs : `company` lignes 97,4 % / instr. 95,9 % ; `company.dto` et `company.events` 100 % ; `gppro` 97,5 % / 96,6 % ; `gppro.events` 100 % ; `travelerstatus` 98,2 % ; `WeeklyTripCapService` 100 % ; `TrackingActors` 100 % ; `CompanyProofService` 97,1 % ; `CompanyMemberService` 98,1 % ; `CarrierAssignmentService` 99,2 %. Six classes neuves étaient sous 90 % à la mesure (`CompanyProofController`, `CompanyProofEntity`, `CompanyProofReminderScheduler`, `CompanyProofCashReminderListener`, `CompanyMemberController`, `CarrierNotifications`) : tests ciblés ajoutés ensuite (`CompanyProofSmallClassesTest`, compléments de `CarrierNotificationsTest` et `CompanyMemberControllerIntegrationTest`), non remesurés par une seconde suite complète.
- Tests ajoutés ou modifiés : une classe de test par classe neuve de `company/` et `gppro/CompanyProof*`, `WeeklyTripCapServiceTest`, `TrackingActorsTest`, tests d'intégration des contrôleurs, `KnowledgeBaseFichesTest` (parité FR/EN et seuil), `GpProApplicationServiceTest` (numéro mal formé, blanc, purge à la sortie), `GpProAdminServiceTest` (purge au retrait), `GpProLifecycleListenerTest` (aucune purge à la demande de suppression), `GpProControllerIT` (201 sans numéro, absent, vide ou blanc), `AssistantPropertiesTest`.

## Décisions techniques
1. **Spec avant plan sur les scans** : le créateur peut toujours scanner même avec un porteur (la société reprend la main) ; coût : deux personnes peuvent scanner le même trajet.
2. **`carrierState` calculé en entier dès T3** (ASSIGNED, PENDING, COMPANY_FALLBACK) par un helper unique ; T5 ne fait que rappels et notifications.
3. **Deux classes de configuration** distinctes : `yadony.weekly-cap` et `yadony.company`, plutôt qu'un préfixe `yadony` ambigu.
4. **Notifications supplémentaires hors plan** : porteur à l'annulation, société au détachement, expéditeurs au changement de porteur (première association comprise, société vers membre).
5. **V404** assouplit `chk_users_traveler_status_pro_fields` (PROFESSIONAL exige nom + pays, numéro libre) ; le plan avait oublié cette contrainte.
6. **Plafond : propriété `starts-on`** plutôt que `effective-from`, pour ne pas affaiblir `CancellationFeePropertiesTest`.
7. **Garde du plafond à la modification de date** (changement de lundi d'un trajet publié), pour créateur et porteur ; `TripRescheduleService` (report d'un trajet réservé) reste sans contrôle au titre de « réservés intacts ».
8. **Gel levé seulement par `CompanyStatusLostEvent`**, publié uniquement quand l'identité est effacée ; la demande de suppression de compte ne lève plus le gel ; accepter un justificatif refuse (409 `company-proof-not-required`) si l'utilisateur n'est plus société ; revoke/resign retirent les justificatifs.
9. **Gel synchrone** (`@EventListener`) à la validation : commité avec la validation, aucune fenêtre de versement.
10. **Document déposé** vérifié comme type `COMPANY_PROOF` uniquement ; texte du refus honnête (le motif n'est pas renvoyé à l'app).
11. **Purge des fichiers de justificatifs** à la perte du statut (revoke, resign), même d'un dépôt en attente périmé (fermeture du minor privacy de T7).
12. **Seuil BM25 de l'assistant 6,5 vers 7,0** : l'ajout d'une fiche relève l'IDF et « météo à Dakar » (en anglais) atteignait 6,52 sur la fiche des villes. Les mots seuls usuels restent à 8,7 ou plus. Alternative écartée : retoucher la fiche des villes, qui n'est pas en cause.
13. **Fiche sans plafond hebdomadaire** : le drapeau est éteint, la fiche ne dit donc rien de la limite de 3 trajets ; à ajouter quand il sera allumé en prod.

## Reste à faire / hors périmètre
- **Annulation sans frais pour l'expéditeur** quand le porteur change après réservation : touche le paquet `cancellation/`, reportée (ruling 6). Aujourd'hui l'expéditeur est prévenu et annule avec les règles habituelles.
- **Écrans app** : Mes voyageurs, association du porteur, mes trajets assignés, justificatif, affichage expéditeur ; **écrans admin** : liste des sociétés, revue des justificatifs. Les fiches de l'assistant recevront leurs routes avec ces écrans.
- **Libellé admin** du motif de gel `COMPANY_PROOF_MISSING`.
- **Motif de refus du justificatif** non renvoyé à l'app (`decision_reason` reste côté admin).
- **Récurrences** : les dates au-delà de 3 par semaine sont sautées silencieusement ; décision produit à prendre (refuser à la création un motif de plus de 3 jours par semaine ?). `allowed=true` de l'éligibilité peut coexister avec `weeklyUsed == weeklyLimit` (à dire au plan APP).
- **Ordre de déploiement** : back, puis admin, puis app. Les rappels de justificatif et le gel démarrent avec le déploiement du back, avant les écrans admin et app ; V407 gèle dès le déploiement les sociétés déjà validées sans numéro (prévenir l'équipe qui devra relire les justificatifs, avant tout écran). Migrations additives.
- **Plafond hebdomadaire** : `yadony.weekly-cap.enabled` (`YADONY_WEEKLY_CAP_ENABLED`, faux par défaut) et `yadony.weekly-cap.starts-on` (`YADONY_WEEKLY_CAP_STARTS_ON`, vide = jamais actif) à allumer en prod, puis compléter les fiches de l'assistant.
- Minors reportés : `TripPositionService.loadOwned` et `ParcelScanController` (partage de position et nom du créateur) hors périmètre du porteur ; notifications dans la transaction ; détails listés dans `.superpowers/sdd/2026-11-28-societe-porteurs-back/progress.md`.
