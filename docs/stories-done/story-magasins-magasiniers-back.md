# Story magasins-magasiniers (Backend)

**Date :** 2026-11-30
**Status :** ✅ Complète (back seulement ; plans APP et ADMIN à écrire)

Spec : `docs/superpowers/specs/2026-11-29-magasins-magasiniers-design.md`. Plan : `docs/superpowers/plans/2026-11-30-magasins-magasiniers-back.md`. Branche `feature/magasins-magasiniers`, construite sur `feature/societe-porteurs` (PR #805, non fusionnée). Rien n'est poussé ni fusionné.

## Résumé

Une société GP Pro peut créer des magasins (lieu, horaires, téléphone facultatif), y rattacher des magasiniers (membres de l'équipe avec un rôle et un magasin), choisir un magasin de départ et/ou d'arrivée sur ses trajets, et faire scanner les quatre passages d'un colis par ses magasiniers (« Colis reçu », « Remettre ce colis », « Colis reçu » à l'arrivée, « Colis livré » avec le code). L'invitation se fait par pseudo ou par lien WhatsApp à usage unique confirmé par la société. Le paiement va toujours au créateur du trajet (la société). Tout est derrière le drapeau `yadony.company.stores.enabled`, éteint par défaut.

## Fichiers créés

Migrations (V413 à V419) :
- `V413__company_stores.sql` : table `company_stores` (horaires JSONB, statut, coordonnées, fuseau).
- `V414__company_member_role.sql` : `role` et `store_id` sur `company_members`, statut `PENDING_CONFIRMATION`, index unique vivant par `(company_id, member_id, role)`.
- `V415__announcement_stores.sql` : `departure_store_id` et `arrival_store_id` sur `announcements`.
- `V416__tracking_event_actor_store.sql` : `actor_id` et `store_id` sur `tracking_events`.
- `V417__tracking_store_arrival_unique.sql` : un seul `STORE_ARRIVAL` par colis.
- `V418__company_invite_links.sql` : table `company_invite_links` (hash du jeton, jamais le jeton).
- `V419__reports_parcel_issue_reasons.sql` : le CHECK `chk_reports_reason` accepte les quatre motifs de problème au guichet.

Paquet `company/` : `StoreEntity`, `StoreRepository`, `StoreService`, `StoreController`, `StoreHours` (horaires, ouvert/fermé, prochain changement), `StoreViews`, `StoreStatus`, `StoreArchivedListener` + `events/StoreArchivedEvent` (retire les magasiniers d'un magasin archivé), `CompanyMemberRole`, `InviteLinkEntity` / `Repository` / `Service` / `Controller`, `InviteLinkPageController` (page publique `/i/{token}`, gabarit `templates/invite/link.html`), `StoreParcelController` + `StoreParcelQuery` + `StoreParcelTab` (colis du magasin, lien WhatsApp), DTO (`StoreRequest`, `StoreResponse`, `StoreView`, `PublicStoreView`, `InviteLink*`, `MembershipResponse`, `StoreParcelResponse`, `AssignedTripDetailResponse`, `ChangeStoreRequest`, `ActiveInviteLinkResponse`).

Paquet `tracking/` : `TrackingActorPolicy` (remplace `TrackingActors`, composant injecté, droits par côté), `TrackingSide`, `HandoverBatchService` (lot du passage 2), `ArrivalBatchService` (lot « Je suis arrivé » / passage 3), `TripArrivalPort`, DTO de lot, `events/StoreArrivalRecordedEvent`.

Autres : `matching/TripStoreSelection`, `TripStorePort`, `StoreArrivalInstructions`, `StoreArrivalTripListener`, `TripArrivalAdapter` ; `signalements/StoreParcelIssueService`, `StoreParcelIssueNotifier`, `StoreParcelIssueNotificationListener`, `events/StoreParcelIssueReportedEvent` ; `auth/PublicStoresPort` (magasins sur le profil public) ; `common/SecretPathProblemAdvice` ; `admin/AdminCompanyViewService` + `dto/AdminCompanyView`.

Fiches assistant : `assistant/kb/{fr,en}/magasins-magasiniers.md`.

## Fichiers modifiés

- `company/CompanyMemberService`, `CompanyMemberController`, `CompanyMemberEntity`, `CompanyMemberRepository`, `CompanyMemberStatus` : rôle, magasin, confirmation, changement de magasin, lecture des liens du magasinier.
- `company/CarrierAssignmentService`, `CarrierController`, `CarrierDeadlineScheduler`, `CarrierKycListener` : le porteur doit être un lien `ACCEPTED` de rôle `TRAVELER` ; gel du porteur au premier TRANSIT avec magasin de départ ; détail du trajet pour le voyageur.
- `company/CompanyProperties`, `application.yml` : drapeau `yadony.company.stores.enabled`, plafonds (20 magasins, 20 liens, 7 jours).
- `matching/AnnouncementService`, `AnnouncementEntity`, `AnnouncementRepository`, `BidService`, DTO d'annonce et de colis : magasins du trajet (adresse copiée dans `pickup_*` / `delivery_*`), verrou après le premier passage, téléphone du magasin dans la fiche colis de l'expéditeur seulement.
- `tracking/TrackingService`, `TrackingController`, `ParcelScanController`, `RecipientController`, `PickupCodeRequestService`, `ParcelSteps`, `TrackingEventEntity`, `TrackingEventType`, `dto/TrackingEventResponse` : droits par côté, `actor_id` / `store_id`, `STORE_ARRIVAL`, libellés « Au magasin · {nom} » / « En route » / « Arrivé au magasin · {nom} » / « Livré » (le nom d'un magasin contient déjà « Magasin de … » : jamais « magasin de Magasin de … »), `step` + `stepLabel`.
- `common/StorageController`, `common/AccentFolding` (bug de repli d'accents corrigé, code partagé), `config/SecurityConfig` (`/i/**` public).
- `signalements/ReportReason`, `ReportController`, `ReportRepository` : quatre motifs de colis, `POST /reports/parcel-issue`.
- `notifications/NotificationPrefsService` : nouveaux types toujours actifs.
- `admin/AdminUserController`, `AdminBidDetailAssembler`, `AdminBidPhotoAssembler`, DTO : magasins, équipe et liens sur la fiche utilisateur ; auteur et magasin de chaque scan sur la fiche colis.
- `auth/ProfilePublicController` + `ProfilePublicResponse` : section « Magasins » sans téléphone.
- `i18n/messages_fr.properties`, `messages_en.properties` : clés des erreurs et notifications.
- `nginx/nginx.conf`, `nginx/nginx.staging.conf` : règle `/i/{jeton}`, jeton masqué dans les journaux.
- `assistant/kb/{fr,en}/societe-voyageurs.md`, `suivi-colis.md` : rôles, lien WhatsApp, confirmation, libellés du suivi.

## Comment ça fonctionne (pour la maintenance)

### Vue d'ensemble du flux

1. La société (compte GP Pro avec raison sociale et pays, `CompanyPolicy.isCompany`) crée un magasin : `POST /company/stores`. Le serveur valide les horaires (7 jours, 3 plages au plus, ouverture < fermeture, sans chevauchement), verrouille la société (`users.lockForUpdate`) pour tenir le plafond de 20 actifs, puis calcule `openNow` / `nextChange` dans le fuseau du magasin à chaque lecture.
2. Elle invite un magasinier : `POST /company/members` avec `{username, role: STOREKEEPER, storeId}` (sans confirmation) ou `POST /company/invite-links` (lien WhatsApp). Le lien porte un jeton de 32 octets aléatoires ; seul son SHA-256 est stocké. La personne ouvre `/i/{token}` (page publique ou app), puis `POST /company/invite-links/by-token/{token}/accept` : KYC `VERIFIED` exigé, consommation du lien sous verrou (usage unique), lien d'équipe créé en `PENDING_CONFIRMATION`, société notifiée. La société confirme ou refuse (`/company/members/{linkId}/confirm` ou `/reject`). Tant que ce n'est pas confirmé, le lien ne donne aucun droit.
3. À la création ou à la modification d'un trajet de société, `departureStoreId` et `arrivalStoreId` (facultatifs, magasins `ACTIVE` de la société) copient l'adresse du magasin dans `pickup_*` / `delivery_*`. Le nom, les horaires et le téléphone restent lus en direct.
4. Les passages :
   - 1 : le magasinier d'un magasin de départ envoie le scan `DEPART` existant (`POST /tracking/events`). `TrackingActorPolicy` vérifie le lien `ACCEPTED`, le rôle, le magasin du côté et le KYC `VERIFIED`, à chaque geste.
   - 2 : `TRANSIT` unitaire, ou `POST /tracking/announcements/{id}/handover-to-carrier` pour tout le trajet (404 drapeau éteint). Avec magasin de départ, un second TRANSIT du même colis répond 200 sans rien créer.
   - 3 : `STORE_ARRIVAL` (`POST /tracking/events`) ou lot `POST /tracking/announcements/{id}/arrived`. Le premier du trajet fait ce que fait `markArrived` (pose `arrivedAt`, publie `TripArrivedEvent`, ferme le trajet) ; les instructions de retrait vides deviennent « {nom}, {adresse}. » du magasin d'arrivée, sans horaires figés (les horaires vivants sont servis par `arrivalStore` : `openNow`, `nextChange`). Le lot `/arrived` répond 404 drapeau éteint (l'app appelle alors `mark-arrived`, ouvert au porteur seulement si `yadony.company.carrier-ui.enabled`).
   - 4 : `POST /tracking/{bidId}/confirm-delivery`, inchangé : code à 6 chiffres, 3 essais, puis code bloqué.
5. Le magasinier lit « Colis du magasin » (`GET /company/stores/{storeId}/parcels`, onglets `À recevoir` / `À livrer`). Pour prévenir un destinataire sans compte, l'app appelle `GET .../parcels/{bidId}/notify-link` (audité) puis ouvre `wa.me` sur le téléphone du magasinier.
6. Un problème au guichet : `POST /reports/parcel-issue` (4 motifs), signalement dans la file Signalements de l'admin, notification de la société et de l'expéditeur.

### Points d'entrée API

Magasins et équipe (société, `hasAnyRole('SENDER','TRAVELER')` car tout compte a SENDER + TRAVELER ; le contrôle réel est métier) :
- `GET/POST /company/stores`, `PUT /company/stores/{id}`, `POST /company/stores/{id}/archive`.
- `GET/POST /company/members`, `GET /company/members/{linkId}/activity?page=&size=` (écran 11 : étapes faites par ce membre sur les trajets de la société, `{bidId, trackingNumber, step, stepLabel, scannedAt, storeName}`, 100 par page au plus, sans nom de client, téléphone ni montant ; 404 pour une autre société et pour un lien magasinier drapeau éteint), `PUT /company/members/{linkId}/store`, `POST /company/members/{linkId}/confirm`, `POST /company/members/{linkId}/reject`, `DELETE /company/members/{linkId}`, `GET /me/memberships`.
- `POST/GET /company/invite-links`, `POST /company/invite-links/{linkId}/revoke`, `GET /company/invite-links/by-token/{token}` (aperçu connecté), `POST /company/invite-links/by-token/{token}/accept`, `POST /company/invite-links/by-token/{token}/refuse` (refus par la personne invitée, connectée : le lien, à usage unique, est révoqué ; idempotent, toujours 204, même pour un jeton inconnu, mal formé, expiré, utilisé ou déjà révoqué ; audit `INVITE_LINK_REFUSED` avec l'identifiant du lien, jamais le jeton ; 404 drapeau éteint), `GET /i/{token}` (page publique, sans compte ; lien valide : bouton principal « Ouvrir dans Yadony » vers `yadony://invite?token={token}`, seul endroit où figure le jeton, au-dessus des boutons des stores).
- `GET /company/stores/{storeId}/parcels`, `GET /company/stores/{storeId}/parcels/{bidId}/notify-link` (magasinier ou société, KYC). « À recevoir » du magasin de départ liste aussi les colis reçus pas encore remis au voyageur (HANDED_OVER sans étape TRANSIT). Chaque ligne porte `side` (`DEPARTURE`/`ARRIVAL`), `announcementId` et, côté départ seulement, `tripParcelCount` (colis du trajet encore au magasin de départ sans TRANSIT, ceux du lot `handover-to-carrier` ; 0 s'il n'y en a aucun).
- `GET /me/carrier-assignments` et `GET /me/carrier-assignments/{announcementId}` : liste et détail des trajets confiés au voyageur, sans nom, téléphone ni montant. Le détail répond 404 `announcement-not-found` drapeau `yadony.company.stores.enabled` éteint ; la liste est servie dès que `yadony.company.stores.enabled` OU `yadony.company.carrier-ui.enabled` est allumé (liste des porteurs de #805), 404 `announcement-not-found` seulement les deux éteints.

Suivi : `POST /tracking/events` (DEPART, TRANSIT, STORE_ARRIVAL), `POST /tracking/announcements/{id}/handover-to-carrier`, `POST /tracking/announcements/{id}/arrived`, `POST /tracking/{bidId}/confirm-delivery`, `GET /tracking/{bidId}/events`.
- `GET /tracking/{bidId}/events` et `GET /tracking/search?number=` lus par un magasinier refusé : 403 `storekeeper-kyc-required` s'il est magasinier d'un magasin du trajet sans KYC vérifié ; 403 `wrong-store` avec `expectedStoreName` (magasin où le colis est attendu : départ jusqu'à HANDED_OVER, arrivée ensuite) s'il est magasinier d'un autre magasin de la société du trajet ; sinon 403 générique inchangé (`forbidden` / `tracking/forbidden`, sans propriété), rien n'est révélé à une autre société.
- `confirm-delivery`, code faux : 422 `code-incorrect` avec l'extension entière `remainingAttempts` (détail inchangé).
- `mark-arrived` et le lot `/arrived` sans magasin d'arrivée : des instructions absentes ou vides gardent celles déjà posées (plus d'écrasement par null) ; fournies, elles remplacent ; avec magasin d'arrivée, celles du magasin remplacent comme avant.

Signalement : `POST /reports/parcel-issue`, photo par `POST /reports/photos`.

Admin (lecture, droits existants) : `GET /admin/users/{id}` (champs `stores`, `members`, `activeInviteLinks`), `GET /admin/bids/{id}/timeline` (`step`, `storeName`, `actorId`, `actorDisplayName` par scan).

### Entités JPA impliquées

- `StoreEntity` → `company_stores` : `company_id`, `name` ≤ 80, `address_label` ≤ 500, `lat` / `lng` DECIMAL(9,6), `country` ISO-2, `timezone` IANA, `phone_e164` (jamais dans un DTO public, un journal, un audit ou une erreur), `opening_hours` JSONB, `status` ACTIVE / ARCHIVED. Soft delete.
- `CompanyMemberEntity` → `company_members` : `role` (TRAVELER par défaut, STOREKEEPER), `store_id` (obligatoire si STOREKEEPER, CHECK), statuts INVITED, PENDING_CONFIRMATION, ACCEPTED, REFUSED, REMOVED, LEFT. Index unique vivant `(company_id, member_id, role)` : une personne peut avoir un lien TRAVELER et un lien STOREKEEPER, jamais deux magasins.
- `InviteLinkEntity` → `company_invite_links` : `token_hash`, `expires_at` (création + 7 jours), `used_at`, `used_by`, `revoked_at`.
- `AnnouncementEntity` → `announcements` : `departure_store_id`, `arrival_store_id`.
- `TrackingEventEntity` → `tracking_events` : `actor_id`, `store_id` (nuls pour l'historique, remplis pour tout nouveau scan, drapeau allumé ou non) ; type `STORE_ARRIVAL` avec index unique par colis.

### Logique métier critique

- **Droits par côté.** Côté départ (passages 1 et 2) : créateur, porteur ou magasinier `ACCEPTED` + KYC `VERIFIED` du `departure_store_id`. Côté arrivée (3 et 4) : idem avec `arrival_store_id`. Un magasinier d'un autre magasin reçoit 403 `wrong-store` (avec `expectedStoreName`). Un membre retiré ou parti perd ses droits tout de suite.
- **Qui voit quoi.** Porteur et magasinier lisent sans montant ni téléphone. Le magasinier ne lit le suivi qu'avec un KYC `VERIFIED` (comme la liste de son magasin), et ne reçoit le GPS et la photo que des étapes de son magasin (`store_id`), jamais ceux de la remise au destinataire ni de l'autre magasin ; créateur et porteur voient tout, comme avant. Le voyageur ne voit aucun nom de personne. Le magasinier de départ voit prénom + initiale de l'expéditeur ; celui d'arrivée, prénom + initiale du destinataire. Le téléphone d'un magasin n'apparaît que dans la fiche colis de l'expéditeur ; celui du magasin de départ seulement pour un colis encore dans la course (ACCEPTED à ARRIVED).
- **Rétrocompatibilité.** `eventType` d'une étape renvoie `TRANSIT` pour `STORE_ARRIVAL` ; `step` porte le vrai type et `stepLabel` le libellé (FR/EN). Les anciens clients continuent de fonctionner.
- **Gel du porteur.** Avec un magasin de départ, le porteur se fige au premier TRANSIT (ou à son propre DEPART), pas au DEPART d'un magasinier.
- **Un côté sans magasin** se comporte exactement comme avant : le voyageur scanne.
- **Argent.** Inchangé : `DeliveryConfirmedEvent` garde le créateur du trajet ; ni le voyageur ni le magasinier ne touchent d'argent.
- **Hors ligne.** `offlineTimestamp` accepté pour DEPART, TRANSIT et STORE_ARRIVAL (rejeté si plus de 5 min dans le futur), jamais pour `confirm-delivery`.
- **Archivage d'un magasin** : 409 s'il sert à un trajet non terminé ; sinon les magasiniers rattachés sont retirés et prévenus. Confirmer un lien magasinier dont le magasin n'est plus actif : 409 `store-not-active`, le lien reste en attente (la société change son magasin puis confirme, ou le refuse).
- **Pushes au magasin de départ.** Au DEPART d'un trajet avec magasin de départ (drapeau allumé), l'expéditeur qui retire lui-même reçoit « Colis reçu au magasin » / « Gardez votre code, le magasin d'arrivée vous le demandera. » (ou « … le voyageur vous le demandera. » sans magasin d'arrivée), et le destinataire suivi « Colis au magasin de départ ». Sans magasin ou drapeau éteint : textes d'avant. Mêmes types de notification (`CONFIRMATION_CODE_READY`, `RECIPIENT_PARCEL_DEPARTED`).
- **Lien d'invitation** : même réponse pour expiré, utilisé et révoqué. Accepter son propre lien est refusé. 20 liens actifs au plus par société.
- **Concurrence.** Verrous pessimistes pour le plafond de magasins, l'usage unique du lien (révocation atomique `revokeIfOpen`), les lots de passages (lot verrouillé avant le droit).

### Events Spring publiés / écoutés

- `StoreArchivedEvent` (publié à l'archivage) → `StoreArchivedListener` retire les magasiniers du magasin et les prévient.
- `StoreArrivalRecordedEvent` (publié au premier `STORE_ARRIVAL`) → `StoreArrivalTripListener` pose `arrivedAt`, publie `TripArrivedEvent`, ferme le trajet et fixe les instructions de retrait.
- `StoreParcelIssueReportedEvent` (publié au signalement) → `StoreParcelIssueNotificationListener` (`AFTER_COMMIT`, `REQUIRES_NEW`) prévient la société et l'expéditeur, jamais l'auteur du signalement.
- `DeliveryConfirmedEvent`, `TripArrivedEvent` : inchangés, publiés aussi pour les gestes de magasinier. `ParcelDepartedEvent` porte maintenant `atDepartureStore` (texte du push au destinataire).

### Pièges et points d'attention

- **Numéros Flyway** : V413 à V419 (numérotées V408 à V414 à l'origine, renumérotées le 02/12). Collisions évitées : `origin/main` a pris V404 (`handover_declarations`) et V408 (`disputes_declaration_types_new_dispute_each_time`) ; #805 a été renumérotée V409 à V412 ; #810 utilise V415 et devra se renuméroter si elle fusionne après celle-ci (ordre de fusion prévu : main, #805, #814). Revérifier `git ls-tree origin/main src/main/resources/db/migration` avant chaque fusion.
- **`COMPANY_INVITE_LINK_ACCEPTED`** et `STORE_PARCEL_ISSUE` sont dans `NotificationPrefsService.ALWAYS_ON` : un test de classification exige que tout type émis y soit classé.
- **`TrackingActors` n'existe plus** : c'est `TrackingActorPolicy`, un composant injecté qui lit `CompanyMemberRepository` et `StoreRepository` (lecture de repository entre paquets, comme `CompanyPolicy`).
- **`StoreHours#openAt` / `nextChange`** prennent une heure locale : seul le calcul de vue dans le fuseau du magasin doit les appeler.
- **Lien d'invitation et journaux** : le jeton est masqué dans les journaux nginx (map `$log_request_uri` et `$log_referer`). Il reste dans le journal d'erreur nginx sur une erreur amont, dans l'URL d'un événement Sentry et dans un éventuel journal d'accès Tomcat.
- **Fiche assistant** : `routes` ne cite que `/profile/gp-pro` et `/tracking`, déjà dans `router.dart` sur `origin/main`. Les routes des nouveaux écrans viendront avec le plan APP (mise à jour des fiches dans la PR jumelle).
- **Verrous** : `updateAnnouncement` qui choisit un magasin verrouille la ligne de l'appelant (la société) avant la ligne trajet, dans le même ordre que `CarrierAssignmentService`. Sans magasin demandé, rien ne change.
- **Variables de déploiement** : `YADONY_COMPANY_CARRIER_UI_ENABLED` et `YADONY_COMPANY_STORES_ENABLED` sont transmises par `deploy-prod.yml` et `deploy-staging.yml` (défaut `false`), le compose les lit par `env_file`.

## Ce que les plans APP et ADMIN devront gérer

### APP

- **Drapeau éteint** : `yadony.company.stores.enabled=false` par défaut. Tous les endpoints magasins, liens et listes du magasin répondent 404 (y compris `handover-to-carrier` et `/arrived`), les champs magasin sont absents. `mark-arrived` n'est ouvert au porteur que si `yadony.company.carrier-ui.enabled` est vrai. Ne pas allumer avant le déploiement du back, de l'app et de l'admin.
- **Liste du magasin** : `GET /company/stores/{storeId}/parcels` renvoie un `PageResponse` (lire `content`, plus `page`, `size`, `totalElements`, `totalPages`, `last`). Chaque ligne porte `canNotifyRecipient`, jamais de téléphone.
- **Prévenir par WhatsApp** : appeler `GET /company/stores/{storeId}/parcels/{bidId}/notify-link` au toucher du bouton, puis ouvrir `wa.me` avec l'URL reçue. Écran 18 : seulement pour un destinataire sans compte.
- **Étapes** : lire `step` (vrai type, dont `STORE_ARRIVAL`) et `stepLabel` ; `eventType` reste l'ancien nom (TRANSIT pour STORE_ARRIVAL) pour les vieux clients. Les libellés sont déjà traduits par le back.
- **Lots** : « Remettre les N colis » = `POST /tracking/announcements/{id}/handover-to-carrier` ; « Je suis arrivé » et réception groupée = `POST /tracking/announcements/{id}/arrived`. Le voyageur « J'ai pris les colis » appelle le même lot.
- **Scan unitaire** : `POST /tracking/events` avec `eventType` `DEPART`, `TRANSIT` ou `STORE_ARRIVAL`. Rejeu d'un `STORE_ARRIVAL` : 200 avec `actorName` et `scannedAt` (écran 28).
- **Hors ligne** : file Hive pour DEPART, TRANSIT, STORE_ARRIVAL avec `offlineTimestamp` ; `ScanSendGuard` couvre `STORE_ARRIVAL` ; délai d'annulation de 10 s pour ces écrans ; « Colis livré » jamais en file. Un refus définitif (403 `wrong-store`, `storekeeper-kyc-required`, lien retiré) retire l'entrée et prévient le magasinier.
- **Code destinataire** : 3 essais puis code bloqué, l'expéditeur en génère un nouveau (corriger la maquette 27, qui disait 5 essais et 24 h).
- **Signalement au guichet** : `POST /reports/parcel-issue` avec `{bidId, reason, photoKey?, side?}` ; motifs `PARCEL_DAMAGED`, `PARCEL_OPENED`, `WRONG_PARCEL`, `PARCEL_MISSING`. Envoyer `side` (`DEPARTURE` ou `ARRIVAL`) selon l'écran : un magasinier d'arrivée qui signale avant la réception reçoit sinon 403 `wrong-store`. Photo par `POST /reports/photos`.
- **Lien d'invitation** : `POST /company/invite-links` renvoie `{url, expiresAt}`. L'URL est `{app.public-base-url}/i/{token}`. Prévoir les App Links (Android) et Universal Links (iOS) sur `/i/*`, la reprise du lien après installation (comme le parrainage), l'aperçu `GET /company/invite-links/by-token/{token}` et l'acceptation `POST .../accept` (422 `kyc-required` si KYC non vérifié). Côté site : `/i/*` dans `yadony-web` (`_redirects`) si `PUBLIC_BASE_URL` est le domaine nu.
- **Erreurs à traiter** : 403 `wrong-store` (avec `expectedStoreName`, écran 29, aussi sur `GET /tracking/{bidId}/events` et `/tracking/search`), 403 `storekeeper-kyc-required` (aussi en lecture du suivi), 422 `kyc-required`, 422 `recipient-not-notifiable`, 422 `code-incorrect` avec `remainingAttempts`, 409 à l'archivage d'un magasin utilisé.
- **Fiche colis expéditeur** : rubrique Lieux avec nom, adresse, horaires, Ouvert/Fermé (`openNow`, `nextChange`), « Itinéraire » et « Appeler » (téléphone du magasin, présent seulement dans cette fiche). Profil public : section « Magasins » sans téléphone.
- **Voyageur** : `GET /me/carrier-assignments/{announcementId}` (trajet, nombre de colis, poids total, colis avec quartier d'arrivée, deux magasins sans téléphone).
- **Fiches assistant** : ajouter les routes des nouveaux écrans dans `magasins-magasiniers.md` (FR et EN, même `id`) dans la PR back jumelle, et dans `router.dart`.
- **PR jumelles** : back fusionné d'abord ; le client tolère l'ancien contrat (champs facultatifs).

### ADMIN

- **`STORE_ARRIVAL`** : exposé tel quel dans la fiche colis admin (`step`) et brut dans `AdminBidPhotoAssembler` (rangé en TRANSIT). Prévoir libellé et icône.
- **Fiche utilisateur** : afficher `stores` (statut, nombre de magasiniers, téléphone visible en admin), `members` (rôle, magasin, statut) et `activeInviteLinks` (jamais de jeton).
- **Fiche colis** : afficher par scan `step`, `storeName`, `actorDisplayName`.
- **Signalements** : quatre nouveaux motifs (`PARCEL_DAMAGED`, `PARCEL_OPENED`, `WRONG_PARCEL`, `PARCEL_MISSING`) à ajouter aux filtres et libellés du front admin ; le magasin et le côté ne sont que dans l'audit `STORE_PARCEL_ISSUE_REPORTED` ; décider si la société ou le porteur est désigné « auteur » pour ouvrir les actions de décision (aujourd'hui aucun auteur n'est déduit pour un signalement de magasinier). Confirmer que la spec §9 « poste Incidents » vise bien la file Signalements (l'admin « Incidents » = litiges).
- **Aucun réglage nouveau** hors le drapeau.

### Déploiement

- `nginx -t` à lancer avant le déploiement : la règle `/i/{jeton}` et les maps de journaux ont été modifiées dans `nginx/nginx.conf` et `nginx/nginx.staging.conf` et n'ont pas été testées par `nginx -t` en local.
- Drapeau `yadony.company.stores.enabled` éteint jusqu'au déploiement des trois (back, app, admin).
- Variable `app.public-base-url` : avec le domaine nu, la règle nginx `/i/` est nécessaire.

## Critères d'acceptation couverts

- [x] Une société crée, modifie, archive ses magasins (20 actifs au plus, horaires validés, `openNow` / `nextChange` calculés) : `StoreService`, `StoreController`.
- [x] Un magasinier est un membre avec rôle et magasin, KYC vérifié à chaque geste, un magasin par société : `CompanyMemberService`, `TrackingActorPolicy`.
- [x] Invitation par lien WhatsApp à usage unique, 7 jours, confirmation par la société : `InviteLinkService`, `PENDING_CONFIRMATION`.
- [x] Un côté sans magasin fonctionne comme avant : tests de non-régression des trajets sans magasin.
- [x] Quatre passages avec auteur et magasin enregistrés : `tracking_events.actor_id` / `store_id`, `STORE_ARRIVAL`.
- [x] Lot « Remettre les N colis » et arrivée groupée : `HandoverBatchService`, `ArrivalBatchService`.
- [x] Code destinataire à 3 essais inchangé, `DeliveryConfirmedEvent` avec le créateur : `confirm-delivery` non modifié sur ce point.
- [x] Téléphone du magasin visible seulement de l'expéditeur dans la fiche colis, jamais dans un DTO public, un journal ou un audit.
- [x] Porteur et magasinier lisent sans montant ni téléphone ; le voyageur ne voit aucun nom.
- [x] Signalement au guichet (4 motifs, photo facultative, notifications) : `StoreParcelIssueService`.
- [x] Lecture admin (société, colis) : `AdminCompanyViewService`, `AdminBidDetailAssembler`.
- [x] Drapeau éteint : 404 sur les endpoints magasins, champs absents, comportement actuel conservé.
- [x] Fiches assistant FR + EN.

## Tests

- `./mvnw test -Dtest='KnowledgeBase*'` : 124 tests, 0 échec (fiches assistant).
- `./mvnw test` après la vague de corrections de la revue finale (suite complète, 2 h 36, 19 461 tests, 7 ignorés comme avant cette branche) : **entièrement vert en un seul passage**, 0 échec, 0 erreur.
- Intermittents vus lors des passages précédents (`V378Dac7CollecteCibleeMigrationTest`, `PaymentRepositoryMobileMoneyCommissionsTest.ventilationMensuelle_neRetientQueLesCommissionsAcquises`, `TripSpaceAlertControllerIntegrationTest.subscribe_refusals`) : cause non établie, verts au rejeu, fichiers non touchés par la branche. Ils ne sont pas retombés au passage final.
- Deux vrais échecs trouvés au premier passage et corrigés (commit `1f348b922`) : `PublicDisplayNameCallersTest` refusait `StoreParcelQuery` (composait prénom + nom à la main : remplacé par `UserEntity#publicDisplayName()`) et `InviteLinkPageController` (libellé de rôle « Voyageur » en dur : remplacé par les clés `invite.page.role.*` des deux bundles).
- Couverture JaCoCo (`target/site/jacoco/index.html`, suite complète après la revue finale) : **96,3 %** des instructions au global (384 402 sur 399 196), 87,6 % des branches. Paquet `company/` : **98,3 %** des instructions, 89,8 % des branches (`company.dto` 100 %, `company.events` 100 %). Autres paquets touchés : `tracking` 94,6 %, `matching` 96,4 %, `signalements` 97 %, `admin` 96 %. Le seuil de 90 % se lit sur les instructions.
- Tests ajoutés ou modifiés : voir les rapports de tâches `.superpowers/sdd/2026-11-30-magasins-magasiniers-back/task-*-report.md` (36 classes de test créées, dont `StoreControllerIntegrationTest`, `TrackingStorekeeperIT`, `AdminCompanyStoresIntegrationTest`, `StoreParcelIssueIntegrationTest`, `V419ReportsParcelIssueReasonsMigrationTest`). `TrackingActors` et son test sont supprimés, remplacés par `TrackingActorPolicy`.

## Décisions techniques

- **Le magasin est un lieu, le magasinier un membre avec un rôle** (approche A de la spec) plutôt qu'un compte de connexion par magasin (un compte partagé ne dit pas qui a scanné) ou qu'un journal de garde séparé (second suivi à côté de l'actuel).
- **Adresse du magasin copiée dans le trajet** à la sélection : les anciennes apps voient toujours une adresse ; nom, horaires et téléphone sont lus en direct.
- **Voyageur sans aucun nom** (spec §8 et écran 32) alors que le point 6 autorisait prénom + initiale : la règle la plus stricte l'emporte. Coût si faux : le voyageur perd l'initiale du destinataire dans l'historique.
- **`hasAnyRole('SENDER','TRAVELER')`** : vérifié, l'inscription donne SENDER + TRAVELER à tout compte ; le contrôle réel reste `TrackingActorPolicy`.
- **Pas de numéro dans la liste du magasin** : l'URL WhatsApp vient d'un appel `notify-link` séparé, tracé dans l'audit (`STORE_RECIPIENT_NOTIFY_LINK`, sans numéro), comme `/bids/{id}/contact`.
- **`STORE_ARRIVAL` accepté sur un colis déjà `ARRIVED`** par « Je suis arrivé » : l'événement est enregistré sans changer le statut ni envoyer de push, pour que le magasinier puisse faire « Colis reçu ».
- **Porteur figé par son propre DEPART** avec un magasin de départ (il tient alors le colis).
- **Page publique du lien servie par le back** (comme `/annonce/{id}`), avec `app.public-base-url`, plutôt que par yadony-web.
- **Lecture admin indépendante du drapeau** : l'admin doit voir les magasins même éteint.
