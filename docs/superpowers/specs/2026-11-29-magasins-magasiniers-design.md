# Magasins et magasiniers d'une société — design

Date : 2026-11-29. Statut : brouillon à valider par le propriétaire.
Construit sur la branche `feature/societe-porteurs` (PR back #805, non fusionnée).
Maquettes validées : https://claude.ai/artifact/TBf9RHiBQV5boNkYkeZt4t (32 écrans, numéros cités ci-dessous).

## Intention et pourquoi

Une société GP Pro travaille avec des points fixes : un magasin à Paris où les expéditeurs déposent, un magasin à Abidjan où les destinataires viennent chercher. Aujourd'hui Yadony ne connaît que le voyageur : c'est lui qui scanne la remise et la livraison, et l'adresse d'un trajet est un simple texte. La société ne peut donc ni scanner au départ et à l'arrivée par ses propres employés, ni montrer ses magasins et leurs horaires.

Objectif : une société crée ses magasins, y place des **magasiniers** (membres de son équipe) qui reçoivent et livrent les colis, et rattache un magasin au départ et/ou à l'arrivée de ses trajets. Le voyageur se contente de transporter.

Les utilisateurs lisent peu. Chaque écran a une action principale, des mots courts, les statuts de l'app.

## Règles décidées par le propriétaire

1. Un magasin est un **lieu** (nom, adresse, horaires, téléphone facultatif), pas un compte.
2. **Un seul type de compte : la personne.** Voyageurs et magasiniers ont leur propre compte Yadony et sont rattachés à la société.
3. **KYC exigé** pour les deux rôles.
4. Le magasinier est rattaché à **un magasin**, pas à un trajet. Il voit et traite les colis qui passent par son magasin.
5. **Un côté suffit** : un trajet peut avoir un magasin au départ seulement, à l'arrivée seulement, les deux ou aucun. Sans magasin d'un côté, ce côté fonctionne comme aujourd'hui (le voyageur scanne).
6. Le voyageur **ne scanne pas** dans un magasin. Ses boutons « J'ai pris les colis » et « Je suis arrivé » sont facultatifs.
7. Quatre passages. Obligatoires : passage 1 (colis reçu au magasin de départ) et passage 4 (colis livré avec le code). Facultatifs : passage 2 (remis au voyageur) et passage 3 (reçu au magasin d'arrivée). Pour 2 et 3, **le premier qui appuie compte** : magasinier ou voyageur.
8. Le paiement va toujours au créateur du trajet (la société) et part, comme aujourd'hui, à la livraison confirmée.
9. **Hors ligne** : « Colis reçu » (passages 1 et 3) et « Remettre ce colis » (passage 2) se mettent en file et partent au retour du réseau. « Colis livré » exige le réseau.
10. Bouton **« Remettre les N colis »** au passage 2 (tout le trajet en un geste).
11. Invitation par **lien WhatsApp** (en plus du pseudo) : lien à usage unique, 7 jours, puis **confirmation par la société**. Par pseudo, pas de confirmation.
12. Le **téléphone d'un magasin** n'est pas public : il apparaît seulement dans la fiche du colis (rubrique Lieux) pour l'expéditeur qui a un colis sur un trajet passant par ce magasin.
13. Mot de l'interface : **Magasinier** (féminin « magasinière »). Code : `STOREKEEPER`.

## Buts, non-buts, anti-buts

**Buts**
- Une société scanne au départ et à l'arrivée avec ses propres magasiniers, sans compte partagé.
- L'expéditeur et le destinataire savent où aller (adresse, horaires, ouvert ou fermé, itinéraire, appel).
- Chaque scan dit **qui** l'a fait et **dans quel magasin** (preuve en cas de litige).

**Non-buts**
- Pas de stock du magasin, pas d'inventaire, pas de transfert entre magasins.
- Pas de droits fins par personne, pas de plusieurs propriétaires pour une société.
- Pas de paiement au magasinier ni au voyageur par Yadony.
- Yadony n'envoie toujours rien au destinataire sans compte : c'est le magasinier qui le prévient par WhatsApp depuis son téléphone.

**Anti-buts (échec même si ça marche)**
- Un colis livré sans code, ou par quelqu'un qui n'est ni du magasin d'arrivée, ni le voyageur, ni le créateur.
- Un lien d'invitation transféré qui donne des droits sans que la société ait confirmé.
- Une régression sur les trajets sans magasin (la grande majorité).
- Un voyageur qui voit les noms, téléphones ou montants des clients.

## Contraintes tirées du code (`feature/societe-porteurs`)

- **Pas d'entité société** : une société est un `UserEntity` GP Pro avec raison sociale et pays (`CompanyPolicy.isCompany`). Les magasins appartiennent donc à un `users.id`.
- **Équipe** : `company_members` (V410), statuts INVITED, ACCEPTED, REFUSED, REMOVED, LEFT, **sans rôle**, index unique partiel `uq_company_members_live (company_id, member_id)`. Invitation par pseudo seulement, délai de 7 jours avant réinvitation, 50 invitations en attente au plus.
- **Scans** : `TrackingEventType` = DEPART, TRANSIT, ARRIVEE. ARRIVEE n'est créé que par `confirm-delivery` (code à 6 chiffres, **3 essais** puis code bloqué, l'expéditeur régénère). `TrackingActors.canScan` = créateur OU porteur (KYC VERIFIED pour le porteur). Endpoints sous `@PreAuthorize hasRole('TRAVELER')`.
- **`tracking_events` n'a ni auteur ni lieu.** L'auteur n'est que dans `audit_log`.
- **DEPART** : un seul par colis (index V48), passe le colis ACCEPTED → HANDED_OVER, génère le code destinataire, publie `ParcelDepartedEvent` (et `ParcelDepositedEvent` en mode `DEPOSIT`). **TRANSIT** : HANDED_OVER → IN_TRANSIT, pas d'index unique.
- **Arrivée** : `POST /announcements/{id}/mark-arrived` (créateur) passe tous les colis HANDED_OVER/IN_TRANSIT en ARRIVED avec `arrival_instructions` (texte). Ce n'est pas un `TrackingEvent`.
- **Adresses du trajet** : `pickup_address_label/lat/lng` et `delivery_address_label/lat/lng`, NOT NULL, copiées, sans lien vers un lieu.
- **Hors ligne** : back accepte `offlineTimestamp` pour DEPART et TRANSIT seulement (rejet si > 5 min dans le futur). App : file Hive `offline_queue` (`OfflineSyncService`), `ScanSendGuard` par `bidId + eventType`, envoi différé annulable 5 s (`sendScheduled`).
- **Destinataire sans compte** : rien n'est envoyé par le back. Les liens `wa.me` existent déjà côté app (`recipient_notified`).
- **Profil public** : `GET /users/{id}/profile-public` → `ProfilePublicResponse`, sans adresse ni magasin.
- **Porteur** : `PUT /announcements/{id}/carrier`, figé dès qu'un colis a un DEPART ; drapeau `yadony.company.carrier-ui.enabled`.
- Règles du dépôt : soft delete, Flyway V(n+1) (dernière : V412 après renumérotation de #805), audit_log immuable, événements entre paquets, RFC 7807, fiches assistant FR+EN, PR jumelles back puis app.

## Approches envisagées

- **A. Le magasin est un lieu, le magasinier un membre avec un rôle — CHOISIE.** Table des magasins, rôle et magasin sur le lien d'équipe, deux magasins facultatifs sur le trajet, droit de scanner étendu au magasinier du bon magasin. Réutilise le code, le paiement, l'audit et la file hors ligne.
- **B. Un compte de connexion par magasin.** Écartée : avec le KYC, un compte partagé ne dit pas qui a scanné.
- **C. Magasinier rattaché au trajet, sans magasins.** Plus rapide, mais pas d'horaires ni de liste, et l'adresse retapée à chaque trajet.
- **D. Journal de garde séparé.** Plus rigoureux, mais un second suivi à côté de l'actuel.

## Conception retenue

### 1. Magasins

Nouvelle table `company_stores` (paquet `company/`), soft delete :
- `company_id` → users(id), `name` (≤ 80, ex. « Magasin de Paris 18e »), `address_label` (≤ 500), `city`, `country` (ISO-2), `lat`, `lng` (DECIMAL 9,6, obligatoires, issus du sélecteur d'adresse existant).
- `phone_e164` facultatif, **jamais** dans un DTO public.
- `timezone` (IANA), proposé d'après le pays, modifiable.
- `opening_hours` JSONB : pour chaque jour (lundi à dimanche), une liste de plages `{"open":"10:00","close":"19:00"}`, liste vide = fermé. Validation : heures valides, ouverture < fermeture, au plus 3 plages par jour, pas de chevauchement.
- `status` : ACTIVE, ARCHIVED.

Règles :
- Seule une société (`CompanyPolicy.isCompany`) crée, modifie, archive ses magasins. 20 magasins actifs au plus par société (réglage).
- **Archiver** un magasin : refusé (409) s'il est le magasin de départ ou d'arrivée d'un trajet non terminé. Les magasiniers rattachés sont détachés (lien retiré, notification).
- Le serveur calcule `openNow` (booléen) et `nextChange` (« ouvre lundi, 9h », « jusqu'à 19h ») dans le fuseau du magasin, renvoyés avec chaque magasin.

Endpoints (société) : `GET/POST /company/stores`, `PUT /company/stores/{id}`, `POST /company/stores/{id}/archive`.

### 2. Équipe : rôle et magasin

Sur `company_members` (nouvelle migration) :
- `role` : `TRAVELER` (défaut, tous les liens existants) ou `STOREKEEPER`.
- `store_id` → company_stores(id), **obligatoire si STOREKEEPER**, nul sinon (CHECK).
- Nouveau statut `PENDING_CONFIRMATION` (lien accepté via un lien WhatsApp, en attente de la société).
- L'index unique vivant devient `(company_id, member_id, role)` sur INVITED, PENDING_CONFIRMATION, ACCEPTED : une personne peut être voyageur ET magasinier de la même société (deux liens), mais un seul magasin par magasinier et par société. Changer de magasin = modifier `store_id` du lien (société seulement, audité).
- Le plafond de 3 trajets par semaine ne concerne que le porteur ; un magasinier n'est pas compté.
- Un magasinier doit avoir un **KYC VERIFIED** pour agir (vérifié à chaque scan, comme le porteur). Il peut accepter une invitation par pseudo avant ; l'acceptation par lien exige le KYC (règle 11, écran 23).
- Le porteur d'un trajet (`carrier_id`) doit être un lien ACCEPTED de rôle TRAVELER (adapter `CarrierAssignmentService`).

Endpoints : `POST /company/members` accepte `{username, role, storeId?}` ; `PUT /company/members/{linkId}/store` ; `POST /company/members/{linkId}/confirm` et `/reject` (lien en PENDING_CONFIRMATION).

### 3. Invitation par lien WhatsApp

Nouvelle table `company_invite_links` : `company_id`, `role`, `store_id`, `token_hash` (SHA-256 du jeton, jamais le jeton en clair), `expires_at` (création + 7 jours), `used_at`, `used_by`, `revoked_at`.
- `POST /company/invite-links` → `{url, expiresAt}`. L'URL porte le jeton (32 octets aléatoires, base64url). L'app ouvre WhatsApp avec le message prêt (écran 5, 20) ; Yadony n'envoie rien.
- Page publique sans compte pour un lien ouvert hors de l'app (écran 21) : nom de la société, rôle, liens des stores. Ne montre rien si le lien est expiré, utilisé ou révoqué (écran 25), même réponse pour les trois.
- Après installation, l'app reprend le lien comme elle le fait pour les liens de parrainage (écran 22).
- `GET /company/invite-links/{token}` (connecté) : aperçu. `POST /company/invite-links/{token}/accept` : exige KYC VERIFIED (sinon 422 `kyc-required`), consomme le lien (usage unique, verrou), crée un lien d'équipe en `PENDING_CONFIRMATION`, notifie la société (écran 24).
- La société confirme ou refuse dans « Mon équipe », section « À confirmer » (écran 4). Tant que ce n'est pas confirmé, la personne ne peut rien faire.
- Lien révocable par la société. Limite : 20 liens actifs par société. Accepter son propre lien : refusé.

### 4. Magasins sur le trajet

Sur `announcements` (nouvelle migration) : `departure_store_id` et `arrival_store_id`, facultatifs, → company_stores(id).
- Seul un trajet créé par une société peut en avoir ; chaque magasin doit être un magasin ACTIVE de cette société.
- Choisir un magasin **copie** son adresse et ses coordonnées dans `pickup_*` (départ) ou `delivery_*` (arrivée). Les anciennes versions de l'app voient donc toujours une adresse. La copie est figée : modifier plus tard l'adresse d'un magasin ne change pas les trajets déjà publiés (le nom, les horaires et le téléphone, eux, sont lus en direct).
- Modifiable comme les adresses aujourd'hui, et **plus après le passage 1 du premier colis** pour le départ, ni après le passage 3 ou une livraison pour l'arrivée.
- Choix dans la feuille d'adresse de l'étape 2 de la création, nouvelle liste « Mes magasins » (écrans 6, 7). Le voyageur s'associe toujours à la création ou après (écran 30, endpoint porteur existant).

### 5. Qui peut faire quoi sur un colis

`TrackingActors` gagne une notion de **côté** :
- **Côté départ** (passages 1 et 2) : créateur, porteur, ou magasinier ACCEPTED et KYC VERIFIED du `departure_store_id` du trajet.
- **Côté arrivée** (passages 3 et 4) : créateur, porteur, ou magasinier ACCEPTED et KYC VERIFIED du `arrival_store_id`.
- Un magasinier n'a aucun droit sur un trajet dont son magasin n'est pas le magasin du côté concerné : 403 `wrong-store` (écran 29, qui montre où le colis doit aller).
- Les endpoints de scan et de livraison passent à `hasAnyRole('SENDER','TRAVELER')` ; le contrôle réel reste `TrackingActors`.
- Un membre retiré ou parti perd ses droits immédiatement (pas d'exception comme pour le porteur, car le magasin a d'autres magasiniers ; la société peut toujours scanner elle-même).

### 6. Les quatre passages

`tracking_events` gagne `actor_id` (→ users, nullable pour l'historique) et `store_id` (→ company_stores, nullable), remplis pour **tous** les nouveaux scans, avec ou sans magasin.

| Passage | Geste | Effet technique | Statut colis | Libellé expéditeur |
|---|---|---|---|---|
| 1. Expéditeur → magasin de départ (obligatoire) | Magasinier scanne, « Colis reçu » (écran 15) | Scan **DEPART** existant (mêmes contrôles : numéro, jeton QR, blocages, code destinataire généré, événements) | HANDED_OVER | « Au magasin de Paris 18e » |
| 2. Magasin → voyageur (facultatif) | Magasinier « Remettre ce colis » / « Remettre les N colis » (écran 16), ou voyageur « J'ai pris les colis » (écrans 12, 32) | Scan **TRANSIT** existant, le premier compte, les suivants répondent 200 sans rien créer | IN_TRANSIT | « En route » |
| 3. Voyageur → magasin d'arrivée (facultatif) | Magasinier scanne, « Colis reçu » (écran 17), ou voyageur « Je suis arrivé » | Nouveau type **`STORE_ARRIVAL`**, un par colis (index unique) | ARRIVED, instructions de retrait = nom, adresse et horaires du magasin d'arrivée | « Arrivé au magasin d'Abidjan, Cocody » |
| 4. Magasin → destinataire (obligatoire) | Magasinier saisit le code, confirme (écrans 19, 26), « Colis livré » | `confirm-delivery` existant, inchangé (3 essais, code bloqué, `DeliveryConfirmedEvent` avec le créateur) | COMPLETED | « Livré » |

Précisions :
- Sans magasin de départ, le passage 1 est le scan DEPART du voyageur d'aujourd'hui (libellé inchangé « Remis au voyageur »). Sans magasin d'arrivée, rien ne change à l'arrivée.
- Passage 2 en lot : `POST /tracking/announcements/{id}/handover-to-carrier` crée un TRANSIT pour chaque colis HANDED_OVER du trajet que l'appelant a le droit de traiter, renvoie le nombre traité. Le voyageur « J'ai pris les colis » appelle le même endpoint.
- Passage 3 : `STORE_ARRIVAL` accepte un colis HANDED_OVER ou IN_TRANSIT (le passage 2 a pu être sauté). Un second appel répond 200 sans rien créer (écran 28 « Colis déjà reçu » avec qui et quand). « Je suis arrivé » du voyageur crée `STORE_ARRIVAL` pour tous ses colis du trajet ; s'il n'y a pas de magasin d'arrivée, il appelle `mark-arrived`, qui est **ouvert au porteur** (il est aujourd'hui réservé au créateur, `AnnouncementService.java:2431`).
- `mark-arrived` sur un trajet avec magasin d'arrivée : garde son effet, mais les instructions par défaut sont celles du magasin.
- Le destinataire avec compte reçoit le push existant `PICKUP_UPDATED`. Pour le destinataire sans compte, l'écran 18 propose au magasinier « Prévenir par WhatsApp » : message prêt (magasin, horaires, « apportez votre code »), lien `wa.me` ouvert sur **son** téléphone, avec l'option « Annuler (10 s) » du scan.
- Annulation après « Colis reçu » : l'envoi différé de l'app passe de 5 à 10 s pour ces écrans. Aucun endpoint d'annulation côté serveur.
- Écran 27 (code incorrect) : corriger la maquette pour dire **la réalité du code : 3 essais**, puis code bloqué, l'expéditeur en génère un nouveau. (La maquette dit à tort 5 essais et 24 h.)

### 7. Hors ligne

- Passages 1 et 2 : déjà en file (DEPART, TRANSIT). Le lot du passage 2 se met en file comme une seule entrée.
- Passage 3 : `STORE_ARRIVAL` accepte `offlineTimestamp` avec la même règle (rejet si > 5 min dans le futur) et rejoint la file Hive. `ScanSendGuard` couvre le nouveau type.
- Passage 4 : jamais en file. Sans réseau, l'écran 14 l'explique.
- Un refus définitif à la synchronisation (403 `wrong-store`, magasinier retiré, KYC invalide) retire l'entrée et prévient le magasinier dans l'écran de la file existant.

### 8. Ce que voit chacun

- **Société** : Moi › section GP Pro › « Mes magasins », « Mon équipe » (écrans 1 à 5), guide « Pour commencer » (3 étapes cochées : magasin, personne, trajet), « Gérer mon trajet » avec le voyageur (écran 30), Activités de chaque membre (écran 11, lecture des scans faits par ce membre).
- **Magasinier** : Activités, bloc « Je travaille pour ETS KONE », « Colis du magasin » avec onglets **À recevoir** (passages 1 et 3 à faire) et **À livrer** (colis ARRIVED), recherche par numéro DON-… ou nom (écran 31), scan par le bouton Suivi existant ou saisie du numéro (écran 14). Il voit numéro, contenu, poids, prénom et initiale de l'expéditeur. **Au magasin d'arrivée seulement**, il voit le prénom et l'initiale du destinataire (pour la confirmation, écran 26) et peut ouvrir WhatsApp vers son numéro (écran 18) : le numéro sert au lien, il n'est pas affiché en clair. Jamais de prix ni de montant.
- **Voyageur** : « Mes trajets à faire » (écran 12) et le détail (écran 32) : trajet, nombre de colis, poids total, chaque colis (numéro, contenu, poids, quartier d'arrivée), magasin où prendre et magasin où déposer. Aucun nom, téléphone ni montant.
- **Expéditeur** : fiche colis, rubrique Lieux (écran 9) : nom du magasin, adresse, horaires, Ouvert/Fermé, boutons « Itinéraire » et « Appeler » (téléphone du magasin, s'il existe). Suivi avec les libellés du tableau ci-dessus.
- **Visiteur** : profil public d'un GP Pro (écran 8), nouvelle section « Magasins » : nom, ville, adresse, horaires, Ouvert/Fermé. **Sans téléphone.**

### 9. Signaler un problème au guichet (lot 2)

Écran 13 : quatre choix (colis abîmé, ouvert, mauvais colis, manquant), photo facultative, aucun texte obligatoire. Disponible pour le magasinier aux passages 1 et 3. Crée un signalement vers le poste « Incidents » existant de l'admin, notifie la société et l'expéditeur, audit. Ne change pas le statut du colis.

### 10. Admin

- Fiche société : liste des magasins (statut, nombre de magasiniers), membres avec leur rôle et magasin, liens d'invitation actifs.
- Fiche colis : auteur et magasin de chaque scan.
- Aucun réglage nouveau hors les limites (magasins, liens).

### 11. Drapeau

`yadony.company.stores.enabled`, éteint par défaut. Éteint : endpoints magasins et liens en 404, champs magasin absents des réponses, `TrackingActors` inchangé. Les colonnes `actor_id`/`store_id` des scans se remplissent quand même.

### 12. Fiches de l'assistant

Nouvelle fiche FR+EN `magasins-magasiniers` (magasins, rôle, les 4 passages, hors ligne, téléphone du magasin) ; compléter `societe-voyageurs` (rôles, lien WhatsApp, confirmation) et la fiche du suivi (libellés « Au magasin », « Arrivé au magasin »). Routes : celles ajoutées dans `router.dart`.

## Lots

1. **Back 1** : magasins (table, endpoints, horaires, ouvert/fermé), rôle et magasin sur l'équipe, magasins sur le trajet, profil public et fiche colis. Fiches assistant.
2. **Back 2** : `TrackingActors` par côté, `actor_id`/`store_id`, `STORE_ARRIVAL`, lot du passage 2, `offlineTimestamp` du passage 3, libellés.
3. **Back 3** : liens d'invitation, `PENDING_CONFIRMATION`, page publique du lien. Puis signalement au guichet.
4. **App** : écrans 1 à 32 dans l'ordre des lots back, file hors ligne étendue, délai d'annulation 10 s.
5. **Admin** : visibilité.

Chaque lot : tests, couverture ≥ 90 %, PR jumelles back puis app/admin, drapeau éteint jusqu'au déploiement des trois.

## Points tranchés après la relecture

Un relecteur a lu ce document comme le constructeur. Ses questions, tranchées ici (mes choix, à vérifier) :

1. **Colis au magasin et annulation.** Un colis HANDED_OVER au magasin de départ est sous la garde de la société, qui est aussi le créateur du trajet (`travelerId`). Les règles actuelles « après remise » (`cancellation/`) s'appliquent donc telles quelles : la responsabilité et la pénalité vont à la société. Si le trajet est annulé, l'expéditeur reprend son colis au magasin ; la fiche colis l'indique avec l'adresse et les horaires. Aucun changement du paquet `cancellation/` hors ce texte affiché.
2. **Gel du porteur.** Avec un magasin de départ, le porteur se fige au **premier TRANSIT** (passage 2) ou au départ effectif du trajet, pas au DEPART (`CarrierAssignmentService.java:46-67`). Sans magasin de départ, rien ne change.
3. **Effets de `STORE_ARRIVAL` sur le trajet.** Le **premier** `STORE_ARRIVAL` d'un trajet fait une fois ce que fait `markArrived` : pose `arrivedAt`, publie `TripArrivedEvent`, ferme le trajet aux nouveaux colis. Les suivants ne touchent qu'au colis scanné. Le délai d'absence du destinataire court depuis `arrivedAt`, comme aujourd'hui.
4. **Rôle TRAVELER.** On ne donne pas TRAVELER au magasinier. On élargit à `hasAnyRole('SENDER','TRAVELER')` les endpoints dont un membre a besoin : invitations et liens (`CompanyMemberController`), scans, livraison, `request-code`, lecture des colis du magasin. Le contrôle réel reste le lien d'équipe et `TrackingActors`.
5. **Idempotence du TRANSIT.** Seulement sur les trajets **avec magasin de départ** : un second TRANSIT d'un même colis y répond 200 sans rien créer. Sans magasin, le TRANSIT reste répétable (escales).
6. **Ce que voit le porteur.** On sépare `canRead` de `canScan`. Le porteur et le magasinier lisent l'étape et les lieux, **sans montant ni téléphone**, et seulement prénom et initiale des personnes. Cela corrige aussi la PR #805, où le porteur lit aujourd'hui le paiement (`TrackingService.java:227-233`). Sans risque pour un ancien client : l'écran porteur de l'app n'est pas encore construit.
7. **Anciennes versions de l'app.** Le champ `eventType` des étapes renvoie `TRANSIT` pour un `STORE_ARRIVAL`. Un nouveau champ `step` porte le vrai type et le libellé. Les nouvelles apps lisent `step`.
8. **`TrackingActors` devient un composant injecté** (il lit les liens d'équipe et les magasins de `company/`, lecture de repository comme `CompanyPolicy`). Ses quatre appelants sont adaptés, dont `StorageController` et `PickupCodeRequestService`.

## Mes choix, à vérifier en lisant

- **Une personne peut être voyageur et magasinier** de la même société, mais **un seul magasin** par magasinier et par société.
- **Adresse du magasin figée dans le trajet** à la sélection ; nom, horaires et téléphone lus en direct.
- **Le magasinier d'arrivée voit prénom et initiale du destinataire** et peut lui écrire sur WhatsApp, sans voir le numéro en clair. Celui du départ voit prénom et initiale de l'expéditeur.
- **Membre retiré = droits perdus tout de suite**, contrairement au porteur.
- **« Je suis arrivé » du voyageur** marque arrivés tous ses colis du trajet d'un coup.
- **Écran 27 corrigé** : 3 essais, comme le code (pas 5 et 24 h).
- Limites : 20 magasins actifs, 20 liens actifs, 3 plages horaires par jour.

## Laissé au constructeur

- Noms exacts des classes, colonnes, endpoints et routes de l'app, dans les conventions du dépôt.
- Forme du message WhatsApp prérempli (texte FR et EN), dans le ton des messages existants.
- Où vit la page publique du lien d'invitation (page HTML du back comme `/tracking/public/{token}`, ou site yadony-web), selon ce qui gère déjà le lien de parrainage.
- Le découpage fin des écrans app en PR, tant que l'ordre des lots back est respecté.
