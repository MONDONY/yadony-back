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
- Migrations `V409__users_professional_number_optional.sql`, `V410__company_members.sql`, `V411__announcement_carrier.sql`, `V412__company_proofs.sql`.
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
- `GpProDocumentEntity` → `gp_pro_documents.company_proof_id` ; `UserEntity` : contrainte `chk_users_traveler_status_pro_fields` assouplie (V409 : PROFESSIONAL exige nom + pays, le numéro est libre).

### Logique métier critique
- **Numéro facultatif mais DAC7.** Le numéro n'est plus requis pour publier, mais `Dac7IdentityResolver` continue de signaler `REGISTRATION_NUMBER` manquant : voulu. Les DTO publics tolèrent un numéro nul.
- **Justificatif au moins un des deux** (numéro ou document), partout dans le monde. Le numéro n'apparaît jamais dans l'audit, les journaux, les erreurs ni les notifications.
- **V412 : rattrapage sans effet en prod.** Il prévoyait de geler les sociétés déjà validées sans numéro, mais V368 imposait le numéro pour tout PROFESSIONAL : le rattrapage gèle 0 ligne en prod. Seules les validations faites après le déploiement sont gelées.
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
- Ne jamais modifier V409 à V412 ; la suite est V(n+1). Numérotées V404 à V407 à l'origine, renumérotées V409 à V412 le 02/12 : main avait pris V404 (déclarations de remise) et V408 (types de litige renouvelables).
- Cycles de paquets `company` <-> `gppro` et `matching` -> `company.dto.CarrierView` tolérés, à surveiller.

## Critères d'acceptation couverts
- [x] Une société sans numéro peut publier — V409, `validateBusiness` (numéro optionnel, mal formé refusé 422).
- [x] Un voyageur est ajouté par pseudo et doit accepter — `CompanyMemberService`.
- [x] Association d'un porteur accepté et vérifié, à la création ou jusqu'au départ, ou aucun — `CarrierAssignmentService`.
- [x] Sans porteur 48 h avant le départ, la société est le voyageur — `CarrierDeadlineScheduler`, `CarrierStates`.
- [x] Le porteur scanne remise et livraison, l'argent va à la société — `TrackingActors`, événements de paiement.
- [x] Justificatif avant le premier versement (au moins un des deux), versements gelés tant qu'il n'est pas accepté, refus puis nouveau dépôt immédiat — `CompanyProofService`, `PayoutHoldEventListener`.
- [x] Un non-société est limité à 3 trajets par semaine (créés + portés), jamais rétroactif — `WeeklyTripCapService` (éteint par défaut).
- [x] Perte du statut sans casser les trajets en cours — `CompanyStatusLostListener`.
- [x] Fiches de l'assistant FR et EN à jour — `societe-voyageurs.md`, `gp-pro.md`.

## Tests
- `./mvnw clean test jacoco:report` → BUILD SUCCESS : 19 109 tests exécutés, 0 échec, 0 erreur, 7 ignorés (préexistants). La première suite complète (avant la vague de corrections) avait eu 2 échecs dans `AnnouncementSearchIncludeFullIntegrationTest`, vert relancé seul ; après le nettoyage des tests société (`CompanyTestData`, décision 17 de la revue) la classe passe dans la suite complète.
- Couverture globale JaCoCo (suite finale) : lignes 96,8 %, instructions 96,2 %.
- Paquets neufs (lignes / instructions) : `company` 99,1 / 98,2 ; `company.dto` et `company.events` 100 ; `gppro` 98,3 / 97,4 ; `gppro.events` 100 ; `travelerstatus` 98,2 / 98,2 ; `WeeklyTripCapService` et `TrackingActors` 100. Aucune classe neuve sous 90 % de lignes ; seul `CarrierController` est à 83,3 % d'instructions (100 % des lignes, branches de sécurité).
- Tests ajoutés ou modifiés : une classe de test par classe neuve de `company/` et `gppro/CompanyProof*`, `WeeklyTripCapServiceTest`, `TrackingActorsTest`, tests d'intégration des contrôleurs, `KnowledgeBaseFichesTest` (parité FR/EN et seuil), `GpProApplicationServiceTest` (numéro mal formé, blanc, purge à la sortie), `GpProAdminServiceTest` (purge au retrait), `GpProLifecycleListenerTest` (aucune purge à la demande de suppression), `GpProControllerIT` (201 sans numéro, absent, vide ou blanc), `AssistantPropertiesTest`, `CompanyProofDocumentCleanupIT` (panne du stockage puis nettoyage), `CarrierDeadlineSchedulerTest` (drapeau éteint, société sans membre), `PayoutHoldEventListenerTest` et `CompanyProofHoldTest` (sortie volontaire : gel conservé), classement des fiches dans `KnowledgeBaseFichesTest`.

## Décisions techniques
1. **Spec avant plan sur les scans** : le créateur peut toujours scanner même avec un porteur (la société reprend la main) ; coût : deux personnes peuvent scanner le même trajet.
2. **`carrierState` calculé en entier dès T3** (ASSIGNED, PENDING, COMPANY_FALLBACK) par un helper unique ; T5 ne fait que rappels et notifications.
3. **Deux classes de configuration** distinctes : `yadony.weekly-cap` et `yadony.company`, plutôt qu'un préfixe `yadony` ambigu.
4. **Notifications supplémentaires hors plan** : porteur à l'annulation, société au détachement, expéditeurs au changement de porteur (première association comprise, société vers membre).
5. **V409** assouplit `chk_users_traveler_status_pro_fields` (PROFESSIONAL exige nom + pays, numéro libre) ; le plan avait oublié cette contrainte.
6. **Plafond : propriété `starts-on`** plutôt que `effective-from`, pour ne pas affaiblir `CancellationFeePropertiesTest`.
7. **Garde du plafond à la modification de date** (changement de lundi d'un trajet publié), pour créateur et porteur ; `TripRescheduleService` (report d'un trajet réservé) reste sans contrôle au titre de « réservés intacts ».
8. **Gel levé seulement par `CompanyStatusLostEvent`**, publié uniquement quand l'identité est effacée ; la demande de suppression de compte ne lève plus le gel ; accepter un justificatif refuse (409 `company-proof-not-required`) si l'utilisateur n'est plus société ; revoke/resign retirent les justificatifs.
9. **Gel synchrone** (`@EventListener`) à la validation : commité avec la validation, aucune fenêtre de versement.
10. **Document déposé** vérifié comme type `COMPANY_PROOF` uniquement ; texte du refus honnête (le motif n'est pas renvoyé à l'app).
11. **Purge des fichiers de justificatifs** à la perte du statut (revoke, resign), même d'un dépôt en attente périmé (fermeture du minor privacy de T7).
12. **Seuil BM25 de l'assistant 6,5 vers 7,0** : l'ajout d'une fiche relève l'IDF et « météo à Dakar » (en anglais) atteignait 6,52 sur la fiche des villes. Les mots seuls usuels restent à 8,7 ou plus. Alternative écartée : retoucher la fiche des villes, qui n'est pas en cause.
13. **Fiche sans plafond hebdomadaire** : le drapeau est éteint, la fiche ne dit donc rien de la limite de 3 trajets ; à ajouter quand il sera allumé en prod.
14. **Drapeau `yadony.company.carrier-ui.enabled`** (faux par défaut, `YADONY_COMPANY_CARRIER_UI_ENABLED`) : tant que l'app n'a pas les écrans du porteur, `CarrierDeadlineScheduler` n'envoie ni rappel ni repli annoncé et `carrier` / `carrierState` sont nuls dans les annonces (recherche et détail). Le planificateur ignore aussi les sociétés sans membre accepté. Allumé dans `application-test.yml`.
15. **`CarrierView` sans pseudo** : seulement `id` et `displayName`. Le pseudo est la clé des invitations et du destinataire par identifiant, il ne doit pas fuiter vers les lecteurs publics (recherche en cache, invités).
16. **`CompanyStatusLostEvent(companyId, releaseHold)`** : le retrait par l'admin lève le gel `COMPANY_PROOF_MISSING` (`true`), la sortie volontaire le conserve (`false`) : seul un admin peut alors le lever. Sans cela, `resign` en un clic débloquait les versements d'une société qui n'a jamais prouvé son existence. Les autres écouteurs s'exécutent dans les deux cas.
17. **Nettoyage planifié des justificatifs** : requête native, qui atteint aussi les fichiers d'un justificatif supprimé logiquement quand leur suppression a échoué au retrait.
18. **Code mort retiré** : `AnnouncementEntity#effectiveCarrierId` n'avait aucun appelant.

## Reste à faire / hors périmètre
- **Annulation sans frais pour l'expéditeur** quand le porteur change après réservation : touche le paquet `cancellation/`, reportée (ruling 6). Aujourd'hui l'expéditeur est prévenu et annule avec les règles habituelles.
- **Écrans app** : Mes voyageurs, association du porteur, mes trajets assignés, justificatif, affichage expéditeur ; **écrans admin** : liste des sociétés, revue des justificatifs. Les fiches de l'assistant recevront leurs routes avec ces écrans. Allumer ensuite `yadony.company.carrier-ui.enabled`.
- **Côté porteur, rien de plus que scanner** : pas d'endpoint pour lister les colis de son trajet, pas de notification utile au scan, pas de partage de position (`TripPositionService.loadOwned` réservé au créateur), pas de « expéditeur absent ». `ParcelScanController` montre le nom du créateur.
- **Libellé admin** du motif de gel `COMPANY_PROOF_MISSING` ; **pas de liste admin des sociétés « sans numéro »** ; **pas de dérogation admin au plafond hebdomadaire**.
- **Justificatif** : motif de refus non renvoyé à l'app (`decision_reason` reste côté admin) ; pas de rappel du numéro après un justificatif sur document seul ; documents du justificatif en images seulement (un Kbis en PDF n'est pas acceptable).
- **Récurrences** : les dates au-delà de 3 par semaine sont sautées silencieusement ; décision produit à prendre (refuser à la création un motif de plus de 3 jours par semaine ?). `allowed=true` de l'éligibilité peut coexister avec `weeklyUsed == weeklyLimit` (à dire au plan APP).
- **Variables non transmises par `deploy-prod.yml`** : `YADONY_WEEKLY_CAP_ENABLED`, `YADONY_WEEKLY_CAP_LIMIT`, `YADONY_WEEKLY_CAP_STARTS_ON` et `YADONY_COMPANY_CARRIER_UI_ENABLED` (donc éteintes en prod tant qu'on ne les ajoute pas ; à ajouter avant d'allumer).
- **Ordre de déploiement** : back, puis admin, puis app. Les rappels de justificatif et le gel des nouvelles sociétés démarrent avec le déploiement du back (avant les écrans admin et app) ; les rappels « choisissez un porteur » restent éteints jusqu'au drapeau `carrier-ui`. Migrations additives.
- **Plafond hebdomadaire** : `yadony.weekly-cap.enabled` (faux par défaut) et `yadony.weekly-cap.starts-on` (vide = jamais actif) à allumer en prod, puis compléter les fiches de l'assistant.
- **Conflits attendus avec la PR #804** sur `AnnouncementSearchResponse` et sur la base de connaissances de l'assistant (fiches, seuil) : à résoudre au rebase de la seconde fusionnée.
- Minors reportés : notifications dans la transaction ; détails listés dans `.superpowers/sdd/2026-11-28-societe-porteurs-back/progress.md`.
