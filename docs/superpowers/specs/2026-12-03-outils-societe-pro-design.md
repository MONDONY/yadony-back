# Colis hors Yadony et outils de société — design

Date : 2026-12-03, révisé le 2026-12-05 après discussion avec le propriétaire. Statut : **VALIDÉ par le propriétaire le 06/12/2026** (maquettes validées).
S'appuie sur : `2026-11-28-societe-voyageurs-rattaches-design.md` (porteurs) et `2026-11-29-magasins-magasiniers-design.md` (magasins, 4 passages), fusionnés (back #805, #814 ; app #907), drapeau `YADONY_COMPANY_STORES_ENABLED` éteint, back en staging seulement.
Maquettes (version du 03/12, à reprendre selon ce document) : https://claude.ai/artifact/DPZvHDAWhrMjs1TD2o7Qfz

## Intention et pourquoi

Un voyageur transporte souvent, en plus des colis réservés sur Yadony, des colis que des gens lui confient directement : un voisin, un client habituel, quelqu'un qui passe au magasin. Ces colis échappent aujourd'hui à Yadony : pas de suivi, pas de code de retrait, rien pour l'expéditeur ni pour le destinataire, et les kilos qu'ils prennent ne sont pas déduits du trajet publié.

Objectif : **tout voyageur** peut enregistrer, sur un de ses trajets, un **colis hors Yadony** : photo, poids, nature, téléphone de l'expéditeur et du destinataire. Le colis entre dans le suivi du trajet (passages, code de retrait), l'expéditeur et le destinataire peuvent le suivre par un lien, puis le retrouver dans l'app s'ils l'installent. Yadony ne voit pas et ne gère pas l'argent de ces colis.

C'est aussi une porte d'entrée : chaque lien de suivi invite l'expéditeur et le destinataire à télécharger l'app et y retrouve leur colis.

Les magasins, l'accès des magasiniers au portail et les outils du patron (décidés le 03/12) restent au programme ; ils traitent les colis hors Yadony comme les autres.

## Décisions du propriétaire

Conversation du 03/12 :
1. Utilisateurs du portail : le GP Pro seul, le patron d'une société, le magasinier au guichet.
2. Le magasinier travaille devant un ordinateur avec un lecteur de codes-barres ou son téléphone ; le QR est sur l'écran du client ou imprimé ; le numéro de suivi identifie aussi le colis.
3. Un seul abonnement, celui de la société ; le magasinier se connecte au portail sans abonnement.
4. Prévenir tous les destinataires d'un trajet en une fois.
5. Yadony gagne sur l'abonnement de Yadony Pro (essai de plusieurs mois, puis mensuel), pas sur les colis hors Yadony.

Conversation du 05/12 (remplace ce qui contredit) :
6. **Tout voyageur**, gratuitement, peut créer un colis hors Yadony sur un de ses trajets, **dans l'app mobile comme sur le web** (bouton « Nouveau colis » sur le trajet). Pas réservé aux sociétés ni aux magasins.
7. Formulaire : **photo du colis**, **poids**, **nature**, **téléphone de l'expéditeur**, **téléphone du destinataire**. **Pas de prix**.
8. **Pas de mot de passe** : le lien de suivi suffit.
9. Envoi du lien à l'expéditeur par le voyageur : bouton **WhatsApp** (message prêt), **Copier le lien**, ou **SMS** envoyé par Yadony **si le voyageur a des crédits** (payé par lui, jamais par Yadony). Le message contient le lien de suivi et un lien pour télécharger l'app.
9 bis. (05/12, précision) **SMS : Yadony paie l'opérateur, puis débite le solde Yadony de l'utilisateur** à chaque envoi, au prix fixé par Yadony. C'est le même solde rechargeable qui sert à payer la commission de Yadony : un seul solde pour la commission et les SMS.
10. **À l'arrivée, rien d'automatique** : le voyageur (ou la société, ou le magasinier) décide d'envoyer un SMS ou un WhatsApp au destinataire.
11. (06/12, remplace la version du 05/12) **Pas de code de retrait pour un colis hors Yadony.** À l'arrivée, le voyageur (ou le magasinier, la société) appuie sur **« J'ai livré »**. S'il ne l'a pas fait, Yadony lui pose la question **24 h après l'arrivée**, dans une **fenêtre bloquante** comme celle de la remise et livraison confirmées : **Livré**, **Pas encore**, **Rendu à l'expéditeur**. « Pas encore » : nouvelle question **24 h plus tard**, et ainsi de suite (délais réglables dans l'admin). Le lien de suivi reste, sans code.
12. L'expéditeur **et le destinataire** peuvent retrouver le colis dans l'app (Suivi, « J'ai un colis en cours », saisie du numéro), et le voient dans Colis comme un colis Yadony, **sans prix ni paiement**.
13. Les colis hors Yadony **comptent dans les kilos du trajet**.
14. Approche **A** : une table à part (voir Approches).

## Buts, non-buts, anti-buts

**Buts**
- Un voyageur enregistre un colis confié en main propre en moins d'une minute, depuis son téléphone.
- L'expéditeur reçoit en un geste du voyageur un lien de suivi et une invitation à installer l'app.
- Le voyageur déclare la livraison ; Yadony le relance tant qu'il ne l'a pas fait.
- Les kilos publiés restent exacts : l'app ne vend pas des kilos déjà pris.
- Expéditeur et destinataire qui installent l'app retrouvent leur colis.

**Non-buts**
- Aucun prix, paiement, commission, frais d'annulation, remboursement, litige Yadony ou versement pour ces colis.
- Pas d'envoi WhatsApp automatique (API WhatsApp Business) : WhatsApp = message prêt ouvert sur le téléphone ou WhatsApp Web du voyageur.
- Pas de SMS automatique : chaque SMS est un geste du voyageur.
- Pas de mot de passe, pas de compte créé pour l'expéditeur ou le destinataire.
- Pas de messagerie Yadony entre l'expéditeur hors Yadony et le voyageur en v1.

**Anti-buts (échec même si ça marche)**
- Un colis hors Yadony qui déclenche une commission, un versement, un remboursement, ou qui entre dans les revenus déclarés du voyageur (DAC7).
- Un inconnu qui rattache à son compte le colis de quelqu'un d'autre.
- Yadony qui paie des SMS, ou des SMS envoyés à des numéros sans colis réel (pompage).
- Des kilos vendus dans l'app alors qu'ils sont déjà pris par des colis hors Yadony.
- Une régression sur les colis payés de l'app.

## Contraintes tirées du code (origin/main 06280beda, repérage du 03/12)

- **Trajet** : `announcements` ; kilos disponibles calculés à partir des bids (`availableKg`, `tripAvailableKg`) ; trajets au m³ (bateau, route volume) ont `availableKg` nul. Publier exige un KYC vérifié (garde existante) : tout créateur de trajet est identifié.
- **Droits de scan** : `tracking/TrackingActorPolicy` (CREATOR, CARRIER, STOREKEEPER par côté, KYC vérifié). Lots existants : `handover-to-carrier` (remise), `/arrived` (« Je suis arrivé », `ArrivalBatchService`), `STORE_ARRIVAL`.
- **Numéro de suivi** : `DON-` + 8 caractères (`BidService.generateTrackingNumber`), unique dans `bids` seulement, pas de reprise sur collision en Java.
- **QR** : URL `{appBaseUrl}/api/v1/tracking/{bidId}/scan` (+ `k` pour les colis payés au dépôt).
- **Code de retrait** : 6 chiffres, généré au DEPART, stocké en clair, 3 essais puis bloqué, régénération 5 fois par 24 h.
- **Page destinataire publique** : `/tracking/public/{trackingToken}` (Thymeleaf), sans limite d'essais.
- **Rattachement destinataire** : l'app rattache déjà un destinataire à un colis Yadony (identifiant Yadony, liens CONFIRMED, back #778 #781).
- **Compte** : téléphone vérifié à l'inscription (Firebase Phone), avec des comptes « numéro déclaré sans vérification » dans les pays sans SMS (app #867) : à exclure du rattachement automatique.
- **SMS** : `notifications/SmsService` (Africa's Talking 221, 225, 223, 237 ; Twilio sinon), blocage par pays réglable ; plafonds anti-pompage pour l'OTP seulement ; aucun coût par SMS connu.
- **Portefeuille** : `WalletService.debit(...)` multidevise, `InsufficientWalletBalanceException`, idempotence ; nouveau type = CHECK SQL à modifier (V347, V357).
- **Magasins et équipe** : `company_stores`, `company_members`, `company_invite_links`, `StoreParcelQuery` (ne liste que des bids), `GET /me/memberships`.
- **Portail** : middleware `pro-only` (abonnement exigé), scanner caméra `QrScanner.vue` (BarcodeDetector).
- **Abonnement** : essai existant `YADONY_BILLING_TRIAL_DAYS` (7 j), règle `ProTrialPolicy` (1 trajet réalisé, jamais client Stripe).
- Dernière migration : V419 (V420 réservée par la PR #810). Règles des dépôts : soft delete, Flyway V(n+1), audit_log immuable, événements entre paquets, RFC 7807, fiches assistant FR+EN, PR jumelles back puis clients, pas de tiret cadratin dans l'interface, libellés de bouton courts.

## Approches envisagées

- **A. Table à part, « colis hors Yadony » — CHOISIE (05/12).** Nouvelle table et nouveau suivi à côté des bids. Aucun chemin d'argent ne peut la toucher. Coût : réécrire pour ce type le décompte des kilos, les passages, le code, le rattachement par téléphone et une carte dans l'app.
- **B. Colis Yadony normal marqué « hors Yadony ».** Réutilise tout le suivi et les écrans, mais oblige à neutraliser chaque chemin qui suppose un expéditeur inscrit ou un paiement (commission, frais d'annulation, remboursements, litiges, versements, statistiques, DAC7). Un oubli touche l'argent ou la fiscalité. Écartée.
- **C. Compte fantôme pour l'expéditeur** (écartée le 03/12 : consentement, cœur des réservations).

## Conception retenue

### 1. Le colis hors Yadony

Table `external_parcels` (paquet dédié, par exemple `externalparcels/`, soft delete) :
- `id`, `announcement_id` (obligatoire), `created_by` (voyageur créateur, porteur, magasinier de départ ou société).
- `tracking_number` : format `DON-XXXXXXXX`, **unique avec les bids** (générateur partagé avec reprise sur collision).
- `public_token` : 32 octets aléatoires base64url, unique ; sert au QR et au lien de suivi.
- `photo_key` (R2, `external-parcels/{id}/{ts}_photo.jpg`, servie par URL signée), `weight_kg`, `content_category` (catégories existantes), `description` facultative.
- `sender_phone_e164` (obligatoire), `sender_first_name` (facultatif), `recipient_phone_e164` (obligatoire), `recipient_first_name` (facultatif). Téléphones chiffrés au repos.
- Pas de code de retrait (décision 11).
- `sender_user_id`, `recipient_user_id` : nuls tant que personne n'a rattaché le colis.
- `status` et horodatages.

**Création** (app et web, bouton « Nouveau colis » sur un trajet) :
- Qui : le créateur du trajet, son porteur, un magasinier du magasin de départ, la société.
- Quand : trajet publié, pas encore arrivé.
- Formulaire : photo (obligatoire), poids (kg), nature (catégories), téléphone de l'expéditeur, téléphone du destinataire, prénoms facultatifs.
- **Kilos** : le poids est déduit des kilos disponibles du trajet. Création refusée (422 avec les kilos restants) si le poids dépasse ce qui reste. Retirer ou annuler le colis rend les kilos.
- Statut initial : **Remis au voyageur** si créé par le voyageur ou le porteur (il a le colis en main) ; **Au magasin** si créé par un magasinier ou la société sur un trajet qui a un magasin de départ.

**Passages** (mêmes mots que l'app, mêmes boutons, y compris les lots existants « Remettre les N colis » et « Je suis arrivé ») :

| Passage | Qui | Statut |
|---|---|---|
| Au magasin de départ (si magasin) | magasinier départ, société | `AT_DEPARTURE_STORE` |
| Remis au voyageur | voyageur, porteur, magasinier départ, société | `WITH_TRAVELER` |
| Arrivé (au magasin d'arrivée ou « Je suis arrivé ») | voyageur, porteur, magasinier arrivée, société | `ARRIVED` |
| Livré (« J'ai livré », ou réponse à la question bloquante) | voyageur, porteur, magasinier arrivée, société | `DELIVERED` |
| Rendu à l'expéditeur (avant arrivée) | voyageur, porteur, société | `RETURNED` |

Événements dans `external_parcel_events` (auteur, magasin, horodatage, type) et audit_log pour chaque geste. Droits calculés par la même politique que les bids (`TrackingActorPolicy`, étendue à ce type).

**Ce que voit chacun**
- Le voyageur : tout ce qu'il a saisi (il a donné les téléphones).
- Le porteur et le magasinier : le prénom et le téléphone saisis, nécessaires pour appeler à l'arrivée.
- Un expéditeur ou destinataire rattaché : son colis, sans le téléphone de l'autre partie ni celui du voyageur.

### 2. Lien de suivi et QR

- URL : `{baseUrl}/c/{publicToken}`. Le QR collé sur le colis (facultatif, imprimé depuis le web ou montré à l'écran) encode la même URL. Le numéro `DON-…` imprimé n'ouvre jamais la page.
- Page publique sans mot de passe (Thymeleaf, comme la page destinataire actuelle) : étapes et heures, trajet (villes, date), magasin de retrait s'il y en a un (nom, adresse, horaires, ouvert maintenant), **code de retrait**, photo du colis, et deux appels : « Installer l'app Yadony » et « Retrouvez ce colis dans l'app avec le numéro DON-… ».
- Jamais de téléphone, de nom complet, de montant, ni d'information sur le voyageur au-delà de son prénom.
- Limite de débit sur `/c/**` (Nginx et `RateLimitRule`) contre l'énumération ; jetons de 32 octets.
- Celui qui a le lien voit le code de retrait : c'est accepté (décision 11). Le message d'envoi le dit : « Ne transférez ce lien qu'au destinataire. »

### 3. Partage par le voyageur

Sur le colis (app et web), à la création puis à tout moment :
- **WhatsApp** : ouvre `wa.me/<téléphone de l'expéditeur>` avec un message prêt : lien de suivi, numéro, lien de téléchargement de l'app.
- **Copier le lien**.
- **SMS** : envoyé par Yadony **au prix fixé par Yadony, débité du solde du voyageur** (ou de la société). Coût affiché, confirmation. Sans crédits suffisants : bouton désactivé, « Rechargez votre solde ». SMS seulement vers les deux numéros du colis ; au plus 3 SMS par colis et par numéro ; plafond quotidien par compte (réglage admin) ; blocage par pays existant.
- À l'arrivée, les mêmes boutons vers le **destinataire** : message prêt avec le magasin ou le lieu de retrait, les horaires et le lien (qui montre le code). Rien n'est automatique.

Pour un trajet avec magasin, l'écran « Prévenir les destinataires » du guichet (décision 4) propose ces gestes pour tous les colis du trajet, Yadony et hors Yadony, avec le total des SMS avant envoi.

### 4. Retrouver son colis dans l'app

- **Rattachement automatique** : à l'inscription ou à la connexion, si le téléphone **vérifié** du compte égale `sender_phone_e164` ou `recipient_phone_e164` d'un colis non livré depuis plus de 30 jours, le colis est rattaché (rôle expéditeur ou destinataire). Les comptes à numéro déclaré sans vérification sont exclus.
- **« J'ai un colis en cours »** (Suivi) : saisie du numéro `DON-…`. Le rattachement n'aboutit que si le téléphone vérifié du compte correspond. Sinon : « Ce colis n'est pas lié à votre numéro. Demandez au voyageur de vérifier le numéro saisi. » Le voyageur peut corriger un téléphone tant que personne n'a rattaché ce côté.
- Dans **Colis**, le colis apparaît avec un badge « Hors Yadony » : photo, étapes, trajet, magasin, code de retrait (destinataire et expéditeur), **sans** prix, paiement, annulation, avis ni litige.
- Notifications push aux comptes rattachés à chaque passage (gratuites).

### 5. Guichet, magasins et outils du patron (repris du 03/12)

- **Accès du magasinier** au portail sans abonnement : mode guichet d'après `GET /me/memberships` (rôle STOREKEEPER ACCEPTED), seul le Guichet de son magasin.
- **Guichet** : champ de saisie unique (lecteur de codes-barres, caméra, numéro tapé), onglets Réception, Remise, Livraison, journal du jour, lots. Reconnaît les deux types de colis (endpoint `lookup` qui accepte URL de QR bid, URL `/c/…` ou numéro). `StoreParcelQuery` étendu avec `kind` (APP, EXTERNAL).
- **Outils du patron** : magasins, équipe, invitations, colis par magasin (deux types), historique des SMS et solde.

### 6. Durée de conservation (choix du rédacteur, à confirmer)

Téléphones, prénoms et photo d'un colis hors Yadony : anonymisés **12 mois après** livraison, retour ou annulation (tâche planifiée). Le numéro de suivi, les étapes et l'audit restent.

### 7. Abonnement

Inchangé dans le principe : Yadony Pro reste payant pour les sociétés (essai de plusieurs mois puis mensuel). La création de colis hors Yadony est **gratuite pour tous** dans l'app ; dans le portail, elle suit l'accès au portail. Durée et règles de l'essai : question ouverte.

## Ordre et lots

1. **Back — colis hors Yadony** : table, numéros, jeton, code chiffré, décompte des kilos, passages et lots, page `/c/…`, rattachement par téléphone, notifications, drapeau `YADONY_EXTERNAL_PARCELS_ENABLED`. Fiches assistant FR+EN.
2. **App — colis hors Yadony** : « Nouveau colis » sur le trajet, liste des colis du trajet avec les deux types, boutons WhatsApp et Copier, livraison avec le code, « J'ai un colis en cours », carte dans Colis.
3. **SMS payants** (back, app, portail) : tarifs par pays et par devise (réglage admin, à valider par le propriétaire avant d'allumer), débit du solde, plafonds, historique, drapeau `YADONY_PAID_SMS_ENABLED`.
4. **Portail** : « Nouveau colis » sur le web, accès magasinier et Guichet, outils du patron.
5. **Abonnement** : essai des sociétés.

Chaque lot : TDD, couverture 90 %, PR jumelles back puis clients, staging d'abord, rien en production sans décision du propriétaire.

## Choix faits par le rédacteur (à vérifier)

- Trajets au m³ (bateau, route au volume) : pas de colis hors Yadony en v1 (les kilos n'y ont pas de sens).
- Statut initial selon qui crée (voyageur = « Remis au voyageur », magasinier = « Au magasin »).
- Un trajet ne s'annule pas tant qu'il porte des colis hors Yadony non livrés et non rendus : le voyageur les marque « Rendu à l'expéditeur » d'abord.
- Plafonds anti-abus : 50 colis hors Yadony par trajet, plafond quotidien de SMS par compte (réglage admin).
- Rattachement automatique limité aux colis de moins de 30 jours et aux téléphones vérifiés.
- Photo obligatoire (preuve de l'état au départ).
- Conservation : 12 mois après la fin, puis anonymisation.
- **Kilos (après relecture)** : trajet en capacité libre (`KG_FREE`) : rien n'est déduit ; trajet dédié issu d'une négociation (kilos promis à un expéditeur) : pas de colis hors Yadony ; sinon le poids est déduit de `availableKg` par un contrôle synchrone dans `matching/` (422 avec les kilos restants si le poids dépasse). Un trajet qui tombe à zéro sort de la recherche comme un trajet plein : c'est voulu.
- **Qui paie un SMS** : le portefeuille de celui qui envoie ; pour un magasinier ou un porteur d'un trajet de société, celui de la société (compte titulaire). Débit dans la devise active du solde, avec la conversion existante ; tout le solde est utilisable (rechargé ou gagné), comme les autres débits du solde unifié. Nouveau type `SMS_DEBIT` (CHECK SQL). Chaque débit apparaît dans l'historique du portefeuille. Reçu avec TVA et mention dans les CGU : à faire vérifier par le comptable avant d'allumer le lot 3.

## Laissé au constructeur

- Noms exacts des tables, endpoints, écrans et routes.
- Format du code-barres imprimé à côté du QR sur le web (Code 128 conseillé).
- Gabarits exacts des messages WhatsApp et SMS (≤ 160 caractères GSM quand c'est possible).
- Lien de téléchargement de l'app (lien unique qui renvoie vers le bon store).
- Paquet back, dans le respect de « un paquet = une feature » et des événements entre paquets.

## Questions ouvertes pour le propriétaire

- Durée et règles de l'essai Yadony Pro pour les sociétés (proposition : 3 mois, sans trajet réalisé exigé, carte au départ).

## Mise à jour du 06/12

Décision 11 remplacée : pas de code de retrait hors Yadony. Partout où ce document parle de code pour un colis hors Yadony (page de suivi, rattachement, messages, guichet), il faut lire : pas de code ; la page de suivi montre les étapes et le lieu de retrait ; la livraison est déclarée par « J'ai livré », avec question bloquante 24 h après l'arrivée puis relance toutes les 24 h tant que la réponse est « Pas encore ». La question « à quoi sert le code de retrait » est close.

## Mise à jour du 06/12 (2) : SMS depuis le téléphone du voyageur

Décision du propriétaire : **les SMS ne passent pas par Yadony** (ni Twilio, ni Africa's Talking, ni débit du solde). Le bouton « SMS » ouvre l'app SMS du téléphone du voyageur (`sms:<numéro>?body=<message>`) avec le message prêt ; le voyageur l'envoie avec son propre forfait. Même principe que le bouton WhatsApp.
Conséquences :
- Les décisions 9 bis et la section « SMS payants », le type `SMS_DEBIT`, les tarifs par pays, les plafonds SMS et le lot « SMS payants » sont **supprimés**.
- Sur le web (Yadony Pro, ordinateur), le bouton SMS n'est proposé que si le navigateur sait ouvrir `sms:` (sinon : WhatsApp et Copier le lien).
- « Prévenir les destinataires » au comptoir : WhatsApp ou SMS ouverts sur le téléphone du magasinier, un destinataire à la fois ; pas d'envoi groupé par Yadony.
- Lots : 1. Back colis hors Yadony ; 2. App ; 3. Yadony Pro (nouveau colis web, comptoir, outils du patron) ; 4. Abonnement.

## Mise à jour du 06/12 (3) : validation

- **Maquettes validées** (page « Colis hors Yadony », faites sur les vraies captures de l'app) : https://claude.ai/artifact/DPZvHDAWhrMjs1TD2o7Qfz
- Formulaire : **nom ET téléphone de l'expéditeur, nom ET téléphone du destinataire, tous obligatoires** (remplace « prénoms facultatifs »). Les colonnes `sender_first_name` / `recipient_first_name` deviennent `sender_name` / `recipient_name`, NOT NULL.
- Points d'entrée retenus : bouton plein « Ajouter un colis » fixé en bas de l'écran Trajet ; badge « HORS YADONY » dans la feuille « Colis dans le trajet » et la liste « Colis » ; « J'ai livré » et « Prévenir » sur la carte d'un colis hors Yadony arrivé ; « Ajouter à mes colis » dans Suivi, onglet « Suivre un colis » (pas de nouvel écran) ; jauge de la valise avec une part « Hors Yadony ».
