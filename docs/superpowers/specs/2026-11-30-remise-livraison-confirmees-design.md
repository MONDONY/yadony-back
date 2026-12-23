# Remise et livraison confirmées par les deux parties

Date : 30/11/2026 · Statut : conception, rien codé · Maquettes : https://claude.ai/artifact/Ux4RZbRP1qiumn6C89Dd6C

## 1. Intention

Les voyageurs oublient d'enregistrer la remise (scan `DEPART`) et la livraison (code de retrait). Le colis reste alors bloqué, et `NoShowScheduler` finit par l'**annuler** alors qu'il voyage.

On ajoute un **filet de sécurité** : quand l'une des parties déclare un geste (« je l'ai donné », « je l'ai livré »), l'autre doit confirmer ou infirmer dans une **fenêtre bloquante** de l'app. Le scan et le code restent la voie normale ; ce système ne sert que lorsqu'ils ont été oubliés.

Règle produit associée : **plus aucune annulation automatique d'un colis accepté**. Quand le système ne sait pas trancher, il ouvre un litige que l'admin arbitre.

## 2. Objectifs, non-objectifs, anti-objectifs

**Objectifs**
- Une remise ou une livraison oubliée se règle entre les deux parties en quelques minutes, sans admin.
- Le voyageur peut confirmer plusieurs colis d'un trajet en un geste (« J'ai tout reçu »).
- L'argent suit les mêmes rails qu'aujourd'hui : une remise confirmée vaut un scan, une livraison confirmée vaut un code.
- Plus aucun colis accepté n'est annulé ou remboursé par une tâche automatique.

**Non-objectifs**
- Remplacer le scan ou le code de retrait.
- Faire répondre le destinataire (seul l'expéditeur confirme la livraison dans cette version).
- Supprimer les annulations décidées par une personne (voyageur qui annule son trajet, expéditeur qui annule avant la remise) : elles restent.

**Anti-objectifs** (échec même si « ça marche »)
- Un voyageur payé (colis payé au dépôt, ou livraison) sur sa seule parole, sans déclaration de l'autre partie ni délai de contestation.
- Une fenêtre bloquante qu'on ne peut quitter ni pour écrire à l'autre partie ni pour joindre le support.
- Une fenêtre qui réapparaît pour un colis déjà scanné ou déjà livré par code.

## 3. Contraintes

- Règles du dépôt : une fonctionnalité = un package, échanges entre packages par événements Spring, soft delete, audit_log immuable, erreurs RFC 7807, migration Flyway nouvelle (V404 au moment de l'écriture, à revérifier à la fusion), couverture ≥ 90 %.
- `PaymentIntent` capturé uniquement après `DeliveryConfirmedEvent`.
- PR jumelles : back d'abord, puis admin, puis app ; l'app tolère l'absence du nouveau point d'accès tant que le back n'est pas en prod.
- Fiches de l'assistant (`assistant/kb/{fr,en}`) mises à jour dans la PR back.
- App : BLoC, GoRouter, boutons dans `stickyBottom`, libellés sur une ligne en FR et EN à 360 dp.

## 4. Approches envisagées

| | Approche | Atout | Défaut |
|---|---|---|---|
| **A (retenue)** | Registre dédié `handover_declarations` + point d'accès « ce que je dois confirmer » + garde dans l'app | Modèle clair, ne mélange pas confirmation et annulation | Une table et un sous-package de plus |
| B | Réutiliser `cancellations` (déclarations d'absence) avec de nouveaux types | Moins de code neuf | Une confirmation rangée dans les annulations ; écrans admin et compteurs d'incidents faussés |
| C | Boutons dans la conversation | Proche de l'idée de départ | Rien n'est bloquant : on peut l'ignorer, ce qui est le problème même |

Le propriétaire a choisi **A** le 30/11.

## 5. Parcours décidés

### 5.1 Remise (expéditeur → voyageur)

Déclencheurs (les deux sont gardés) :
1. **Spontané** : dès que le colis est `ACCEPTED`, l'expéditeur peut appuyer sur « J'ai donné mon colis » (page du colis et conversation).
2. **Relance** : **2 h avant la date limite de dépôt**, si aucun scan `DEPART` n'existe → notification + écran 1 « Avez-vous remis votre colis à X ? » (Oui, je l'ai donné / Non, pas encore). Toucher la notification hors de l'app ouvre l'app directement sur cet écran, bloquant. Les relances suivantes suivent le § 5.7.

Aucune question si un `DEPART` existe, ni si une déclaration d'absence de l'expéditeur (`SENDER_NO_SHOW`) est déjà en cours : le parcours d'absence existant décide.

Quand l'expéditeur dit « donné » :
- Le voyageur reçoit une notification, puis l'**écran 2** (bloquant) : la liste de **tous les colis de ce trajet** déclarés donnés et pas encore confirmés, chacun avec Pas reçu / Reçu, et un bouton **J'ai tout reçu**.
- **Reçu (un colis)** → écran 3 « Avez-vous bien reçu le colis de X ? » (Oui, je l'ai reçu / Retour) → écran 4 photo **facultative** (Passer possible).
- **J'ai tout reçu** → écran 2a, écran complet : « Vous certifiez avoir reçu ces N colis ? » avec la liste et le total → Oui, je certifie → écran 2b : photos **facultatives**, un emplacement par colis, « Passer sans photo ».
- Effet d'un « Reçu » : identique au scan `DEPART` (statut `HANDED_OVER`, code de retrait créé et envoyé, `ParcelDepartedEvent`, et pour un colis payé au dépôt `ParcelDepositedEvent`). Le numéro de suivi n'est pas demandé.
- **Pas reçu** → écran 3b « Êtes-vous sûr de ne pas avoir reçu ce colis ? » qui montre l'expéditeur (nom, photo) et le détail du colis (contenu, poids, date de remise déclarée) → **Oui, je ne l'ai pas reçu** → **un litige admin `HANDOVER_DENIED` s'ouvre immédiatement** (décision du propriétaire, 01/12), et l'expéditeur est prévenu : notification + **écran 5** « X dit ne pas avoir reçu votre colis. Un litige est ouvert, l'équipe Yadony va vous contacter. » L'écran 5 se ferme par « J'ai compris » ; le lien « Je me suis trompé, je ne l'ai pas encore donné » retire la déclaration et clôt le litige (colis toujours `ACCEPTED`).
- Le voyageur peut corriger « Pas reçu » en « Reçu » depuis la page du colis tant que le litige n'est pas tranché : la correction clôt le litige en le notant à l'admin.

### 5.2 Livraison (voyageur → destinataire)

Déclencheurs :
1. **Spontané** : le voyageur appuie sur « J'ai livré » (page du colis) une fois le trajet parti (même règle que `assertTripDeparted`).
2. **Relance** : la date d'arrivée est passée et aucun code n'a été saisi → écran 6 « Avez-vous livré le colis de X ? » (Oui, je l'ai livré / Pas encore), photo de remise facultative.

Quand le voyageur dit « livré » :
- L'expéditeur reçoit une notification, puis l'**écran 7** (bloquant) : photo éventuelle du voyageur, date et lieu, Pas reçu / Reçu, et le compteur « validée automatiquement dans 47 h ».
- **Reçu** → effet identique au code : `COMPLETED`, événement `ARRIVEE`, `DeliveryConfirmedEvent` (paiement libéré).
- **Silence** → rappels, puis **validation automatique 48 h** après la déclaration, avec le même effet et un audit `DELIVERY_AUTO_CONFIRMED`. **Condition** (décision du propriétaire) : l'app de l'expéditeur a déjà appelé `GET /me/pending-confirmations` au moins une fois (horodatage `users.pending_confirmations_seen_at`), preuve qu'elle sait afficher l'écran 7. Sinon : rappels par notification et e-mail, puis **litige admin** `DELIVERY_UNCONFIRMED` à 48 h au lieu de la validation automatique.
- **Pas reçu** → le voyageur reçoit l'**écran 8** (bloquant, paiement bloqué) : **Contester** (litige admin) ou **Je ne l'ai pas livré** (déclaration retirée, colis de nouveau « à livrer »).
- L'expéditeur peut aussi dire « Reçu » de lui-même à tout moment après le départ, sans déclaration du voyageur.

### 5.3 Fenêtre bloquante

Tant qu'au moins une réponse est attendue de l'utilisateur, l'app affiche l'écran correspondant par-dessus tout le reste et il ne se ferme pas. Deux sorties seulement : écrire à l'autre partie (la conversation s'ouvre, puis on revient à la fenêtre) et contacter le support. Les éléments s'enchaînent par ordre d'ancienneté ; les colis d'un même trajet sont groupés sur un seul écran.

### 5.4 Fin des annulations automatiques

- `NoShowScheduler` : n'appelle plus `recordTravelerNoShow` ni `expireUnconfirmedCashHandover`. À la place, pour un colis `ACCEPTED` sans `DEPART` dont le trajet est parti depuis plus de 24 h et sans accord des deux parties, il ouvre **une fois** un litige admin de type `HANDOVER_UNCONFIRMED`. Le colis n'est ni annulé ni remboursé.
- `NoShowContestationTimeoutJob` : une déclaration « expéditeur absent » non contestée n'annule plus le colis ; elle ouvre un litige de type `SENDER_NO_SHOW_UNCONTESTED` que l'admin tranche (annulation et remboursement possibles par sa décision).
- **Espèces comprises** : un colis payé en espèces part aussi en litige `HANDOVER_UNCONFIRMED`, plus d'`expireUnconfirmedCashHandover` automatique (règle du propriétaire : aucune annulation automatique). La commission reste bloquée jusqu'à la décision de l'admin.
- Les annulations décidées par une personne ne changent pas.
- Les deux changements ci-dessus sont couverts par le même drapeau (§ 6.1) : éteint, les deux tâches gardent leur comportement actuel.

### 5.5 Coexistence avec les signalements d'absence (choix de l'assistant)

Une déclaration est refusée (422 `absence-report-open`) tant qu'un signalement d'absence est ouvert sur la même étape : `SENDER_NO_SHOW` pour la remise, `RECIPIENT_NO_SHOW` ou `TRAVELER_DELIVERY_NO_SHOW` pour la livraison. Le parcours d'absence existant décide seul, ce qui évite un double versement par la garde échue (`UnclaimedParcelScheduler`) et par la déclaration. L'app masque alors les boutons de déclaration et la relance n'est pas envoyée.

### 5.6 Colis en attente d'un litige (choix de l'assistant)

Le colis garde son statut (`ACCEPTED`, ou `HANDED_OVER` et au-delà) pendant le litige ; capacité, gains affichés et écrans « à traiter » restent ceux de ce statut. Les nouveaux litiges suivent l'alerte admin existante des litiges ouverts (même échéance que les autres types). Sur un trajet de société (back #805, non fusionné au 30/11), c'est le porteur qui fait le trajet qui reçoit les écrans voyageur ; tant que #805 n'est pas fusionné, c'est `announcement.travelerId`.

## 6. Ce que ça construit

### 6.1 Back

- **Sous-package `tracking/declaration/`** (la remise et la livraison sont déjà dans `tracking/`, ce qui évite d'injecter un service d'un autre package).
- **Table `handover_declarations`** (migration V404, à vérifier) : `id`, `bid_id`, `stage` (`HANDOVER` | `DELIVERY`), `declared_by` (`SENDER` | `TRAVELER`), `declarer_id`, `status`, `declared_at`, `responded_at`, `response_photo_key`, `auto_confirm_at` (livraison seulement), `dispute_id`, champs de `BaseEntity`. Au plus une déclaration ouverte par (`bid_id`, `stage`) : index unique partiel.
- **Statuts** : `PENDING` → `CONFIRMED` | `DENIED` ; `DENIED` → `CONTESTED` (litige ouvert) | `WITHDRAWN` (le déclarant reconnaît) | `CONFIRMED` (correction) ; `PENDING` → `AUTO_CONFIRMED` (48 h, livraison) ; `SUPERSEDED` quand un scan ou un code arrive entre-temps.
- **Points d'accès** (authentifiés, propriété vérifiée sous verrou du colis comme `recordScan`) :
  - `GET /me/pending-confirmations` : la liste de ce que l'utilisateur doit traiter, avec un `kind` par écran (`ASK_SENDER_HANDOVER`, `CONFIRM_HANDOVER`, `CONFIRM_HANDOVER_DENIAL`, `HANDOVER_DENIED_NOTICE`, `ASK_TRAVELER_DELIVERY`, `CONFIRM_DELIVERY`, `DELIVERY_DENIED`), le colis, l'autre partie, le trajet et, pour la livraison, `autoConfirmAt`.
  - `POST /bids/{id}/declarations` : déclarer (remise par l'expéditeur, livraison par le voyageur), ou répondre « pas encore » à une relance.
  - `POST /declarations/{id}/respond` : `CONFIRM` (avec `photoKey` facultative) | `DENY` | `CONTEST` | `WITHDRAW`.
  - `POST /announcements/{id}/declarations/confirm-all` : « J'ai tout reçu » pour une liste explicite d'identifiants de colis (rejet 422 si l'un d'eux n'est plus en attente, pour ne jamais certifier ce que l'écran ne montrait pas).
- **Effets** : les effets du `DEPART` et de `confirmDelivery` sont extraits de `TrackingService` en méthodes partagées et appelés par les deux chemins (scan/code et déclaration), pour que l'argent, les codes, les notifications et les événements restent identiques. Méthode de scan enregistrée : nouvelle valeur `ScanMethod.DECLARATION`.
- **Tâche horaire** (dans `tracking/declaration/`) : relances remise et livraison, rappels de livraison, validation automatique à 48 h, passage en `SUPERSEDED`. Idempotente, une transaction par colis, verrou du colis.
- **Litiges** : publication de `DisputeOpenedEvent` avec les nouveaux types `HANDOVER_DENIED`, `DELIVERY_DENIED_CONTESTED`, `HANDOVER_UNCONFIRMED`, `DELIVERY_UNCONFIRMED`, `SENDER_NO_SHOW_UNCONTESTED` ; `DisputeOpenedEventListener` gagne une branche générique pour ces types.
- **Audit** : chaque déclaration, réponse, validation automatique et litige ouvert est journalisé.
- **Notifications** : push (et e-mail selon les préférences) à chaque déclaration et réponse, avec un type FCM `HANDOVER_CONFIRMATION_PENDING` qui fait recharger la liste à l'app.
- **Trace dans la conversation** : un message système par déclaration et par réponse, pour que les deux parties voient l'historique.
- **Drapeau** `yadony.handover-declarations.enabled` (éteint par défaut, allumé en staging). Éteint, `NoShowScheduler` garde son comportement actuel.
- **Fiches de l'assistant** FR + EN : nouvelle fiche « Confirmer la remise ou la livraison », et mise à jour des fiches remise, livraison et absence.

### 6.2 Admin (dony-admin + points d'accès back)

Décision du propriétaire : sur les litiges `HANDOVER_DENIED`, `DELIVERY_DENIED_CONTESTED`, `HANDOVER_UNCONFIRMED`, `DELIVERY_UNCONFIRMED` et `SENDER_NO_SHOW_UNCONTESTED`, l'admin tranche **le statut du colis**, en plus de l'argent :
- **Remis** → mêmes effets qu'un scan `DEPART` (code de retrait, `ParcelDepartedEvent`, `ParcelDepositedEvent` si payé au dépôt) ;
- **Livré** → mêmes effets qu'un code (`COMPLETED`, `ARRIVEE`, `DeliveryConfirmedEvent`) ;
- **Pas remis** → annulation et remboursement de l'expéditeur par le parcours d'annulation existant (`cancellation/`, déclenché par événement).

Back : un point d'accès admin `POST /admin/disputes/{id}/parcel-decision` (`@PreAuthorize("hasRole('ADMIN')")`, audit, verrou du colis) qui réutilise les effets partagés de `TrackingService` via événement. Admin : trois boutons sur la fiche du litige. Ordre de fusion : **back → admin → app**.

### 6.3 App

- **Feature `handover_confirmation/`** (`bloc/`, `data/`, `presentation/`).
- **`PendingConfirmationGate`** sur le modèle de `MaintenanceGate` : enveloppe l'app, interroge `GET /me/pending-confirmations` au lancement, au retour au premier plan et à la réception du type FCM. Liste non vide → l'écran correspondant s'affiche par-dessus tout (`PopScope(canPop: false)`) ; la conversation et le support restent accessibles et ramènent à la fenêtre.
- **Écrans** : les 10 de la planche (1, 2, 2a, 2b, 3, 4, 5, 6, 7, 8), plus les boutons « J'ai donné mon colis », « J'ai livré » et « Reçu » sur la page du colis.
- **Compatibilité** : un 404 sur le nouveau point d'accès est traité comme « rien en attente ».

### 5.7 Rythme des relances (décision du propriétaire, 01/12, bornée le 23/12)

Le rythme d'origine (toutes les 2 h, 5 fois, puis toutes les heures sans fin, avec un e-mail à chaque fois) a envoyé des dizaines de messages aux mêmes personnes et contribué au classement de nos e-mails en spam. Il est remplacé par :

- **Une première notification et 3 rappels au maximum, puis plus rien.** L'e-mail part **une seule fois**, avec la première notification ; les rappels sont des push seuls (`reminder=true`).
- **Remise** (« Avez-vous donné ? » à l'expéditeur, 2 h avant la date limite de dépôt ; « X dit vous avoir donné son colis » au voyageur) : rappels 2 h, puis 4 h, puis 18 h après la notification précédente. Sans réponse, le litige `HANDOVER_UNCONFIRMED` s'ouvre 24 h après le départ, comme avant.
- **« Avez-vous livré ? »** au voyageur : un rappel par jour, 3 jours. Sans réponse un jour après le dernier rappel, alerte admin `DELIVERY_UNANSWERED_<colis>` : à appeler. La question reste posée dans l'app.
- **« Pas encore »** est une réponse : la question revient plus tard (2 h pour la remise, 24 h pour la livraison) avec ses 3 rappels devant elle, sans nouvel e-mail.
- **« X dit avoir livré »** à l'expéditeur : inchangé (rappels à 24 h et 44 h, validation à 48 h), l'e-mail en moins sur les rappels.
- **Pause de nuit** : aucune relance entre 22 h et 7 h à l'heure locale du destinataire de la relance (fuseau de l'utilisateur s'il est connu, sinon celui de la ville de départ du trajet pour la remise et de la ville d'arrivée pour la livraison). Une relance tombant dans la pause part à 7 h ; le compteur ne la saute pas. Le délai de 48 h de la validation automatique, lui, n'est pas suspendu.
- La tâche des relances tourne au moins toutes les 15 min, avec un compteur `reminder_count` et `next_reminder_at` par déclaration. Réglages : `yadony.handover-declarations.handover-reminder-gaps`, `delivery-question-gaps`, `unanswered-after`.

## 7. Choix faits par l'assistant (à vérifier)
- Litige `HANDOVER_UNCONFIRMED` ouvert au départ du trajet + 24 h sans accord.
- Rappels livraison : à 24 h et à 44 h après la déclaration.
- Seul l'expéditeur confirme la livraison, pas le destinataire.
- L'app ne bloque que l'interface : le back ne refuse pas les autres actions d'un utilisateur qui a une réponse en attente.

## 8. Laissé au builder

- Nom exact et numéro de la migration, colonnes d'index.
- Source de la « date d'arrivée » d'un trajet (champ existant ou départ + durée), et repli si elle manque.
- Découpage des effets partagés dans `TrackingService`.
- Textes exacts des notifications et des fiches de l'assistant (FR et EN).
- Détection « colis détecté » sur l'écran photo : simple cadre visuel, aucune reconnaissance d'image en v1.
