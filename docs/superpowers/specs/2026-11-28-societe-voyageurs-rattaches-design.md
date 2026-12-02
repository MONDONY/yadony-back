# Société et voyageurs rattachés (porteurs) — design

Date : 2026-11-28. Statut : brouillon à valider par le propriétaire.

## Intention et pourquoi

Des comptes publient un trajet chaque jour. Une personne seule ne peut pas voyager chaque jour entre deux pays sans même placer de retour : ce sont des sociétés ou des groupes de GP, qui ont une structure et plusieurs voyageurs. Aujourd'hui Yadony ne sait pas les représenter : un compte égale une personne, qui est à la fois celle qui publie, celle qui touche l'argent et celle qui scanne les colis.

Objectif : permettre à une société de publier autant de trajets que son activité le demande, tout en gardant sur le terrain un voyageur réel et identifié par trajet.

## Règles décidées par le propriétaire

1. **Celui qui crée le trajet touche l'argent.** Pour un trajet de société, c'est la société.
2. **Plafond des non-sociétés : 3 trajets par semaine.** Il compte les trajets que la personne a créés ET ceux auxquels elle est associée comme porteur, même si elle ne les a pas créés.
3. **Rattachement sur invitation uniquement.** La société ajoute un voyageur par son pseudo dans une rubrique « Mes voyageurs ». Le voyageur doit accepter. Pas de rattachement libre par le voyageur.
4. **Association libre.** La société associe un membre à un trajet à la création ou après, jusqu'au début du trajet. Elle peut aussi ne pas en associer. Elle peut changer ou retirer le porteur tant que le trajet n'a pas commencé.
5. **Réservable sans porteur.** Un trajet sans porteur associé peut recevoir des réservations et des paiements. L'expéditeur voit « voyageur à confirmer ».

## Buts, non-buts, anti-buts

**Buts**
- Une société publie plusieurs trajets par semaine, sans être bloquée par le plafond des particuliers.
- Un voyageur de l'app peut être le porteur identifié et scanner les colis d'un trajet de société.
- Un expéditeur sait toujours qui porte son colis dès que c'est connu.

**Non-buts**
- Le voyageur ne touche aucun paiement via Yadony : la société le rémunère hors plateforme.
- Pas de rattachement libre ni de liste de trajets ouverts à rejoindre.
- Pas de rôles fins dans la société (un seul compte propriétaire pilote).

**Anti-buts (échec même si ça marche techniquement)**
- Un colis remis sans porteur identifié et vérifié.
- Le plafond de 3 par semaine contourné en se faisant rattacher à des trajets de société.
- Une régression sur les paiements, les annulations ou les litiges des trajets existants.

## Contraintes tirées du code (origin/main du back)

- `announcement.travelerId` est lu à environ 547 endroits (négociation, paiement, annulation, notifications, litiges, scans). Il reste le créateur ET le bénéficiaire du paiement. On ne le réutilise pas pour le porteur.
- Les scans de `TrackingService` (remise, livraison, environ lignes 325 et 537) sont réservés à `announcement.travelerId`. C'est le point de contrôle d'accès à ouvrir au porteur, en plus du créateur.
- Limite actuelle : `PublishingEligibilityService` compte par mois civil, d'après `users.monthly_trip_limit` réglé en admin, nulle par défaut (donc illimité), GP Pro validé exempté. Elle compte les trajets publiés d'après la date de publication.
- GP Pro existe déjà : `gp_pro_applications` (raison sociale, numéro d'entreprise chiffré, pays), `users.gpPro`. KYC de la personne via Didit.
- Règles du dépôt : soft delete, migrations Flyway V(n+1) seulement, audit_log immuable, événements Spring entre paquets, RFC 7807 pour les erreurs.
- Fiches de l'assistant (`assistant/kb/{fr,en}`) à mettre à jour dans la PR back jumelle, avec les routes de l'app. Règle des PR jumelles back puis app.

## Approches envisagées

- **A. Porteur à côté du créateur — CHOISIE.** Le trajet garde `travelerId` (société : négociation, argent, annulation, litiges). On ajoute un champ porteur facultatif et une table des membres. Le porteur voit ses trajets assignés, scanne, apparaît à l'expéditeur. Impact limité à quelques endroits.
- **B. Délégation complète (le porteur agit au nom de la société).** Fidèle à « être considéré comme le voyageur », mais touche les paiements et 547 usages. Risque trop élevé.
- **C. Porteur nommé sans droits.** Simple, mais la société scanne elle-même : ne résout pas le besoin d'un voyageur sur le terrain.

## Conception retenue

### Société
- Une société = un GP Pro validé qui a renseigné **raison sociale et pays**. Le **numéro d'entreprise (SIRET, NINEA, RCCM…) est facultatif** (décision du propriétaire) : il ne bloque ni la demande, ni la publication, ni l'invitation de voyageurs. Un GP Pro validé sans raison sociale n'est pas une société : il reste soumis au plafond de 3 par semaine.
- Relances : bandeau dans l'app et notification pour inviter à renseigner le numéro, au plus une relance par semaine, tant qu'il manque.
- Admin : point d'attention « sans numéro » dans la revue des demandes et la liste des sociétés (protège contre le contournement du plafond par une fausse raison sociale).
- **Le numéro est exigé avant le premier versement** (décision du propriétaire). Il est nécessaire pour la déclaration DAC7 du 31/01/2027 (le numéro d'immatriculation manque aujourd'hui dans les données du back).
  - **Paiement en liquide :** aucun versement ne passe par Yadony, donc rien ne déclenche l'exigence. Après le premier trajet de la société terminé en liquide, rappel automatique « vous vous êtes constitué en société, fournissez votre numéro ». L'admin peut aussi envoyer ce rappel à la main depuis la fiche de la société.
  - **Justificatif : au moins un des deux, partout.** En France comme à l'étranger, la société fournit un numéro d'entreprise (SIRET en France, numéro local ailleurs), un document prouvant qu'elle est bien une société, ou les deux. Au moins un est exigé ; le document est facultatif quand il y a un numéro, et le numéro est facultatif quand il y a un document. L'admin examine la demande et l'accepte ou la refuse (poste de revue existant « GP Pro », avec un nouveau type de demande « justificatif de société »).
  - **Refus :** la société peut refaire une demande tout de suite ; le versement reste bloqué tant que le justificatif n'est pas accepté.
  - **Point à regarder par le constructeur :** la fiche GP Pro dit que les documents sont supprimés dès la décision. Pour un justificatif de société, décider de ce qu'on conserve (au moins le numéro et la décision) avec la protection RGPD déjà en place pour les numéros chiffrés.
- Seule une société peut avoir des membres et associer un porteur.

### Mes voyageurs (équipe)
- Nouvelle table de liens société ↔ voyageur : statuts invitée, acceptée, refusée, retirée. Soft delete.
- Ajout par pseudo en réutilisant la recherche par identifiant existante. Le voyageur reçoit une notification et accepte ou refuse dans l'app.
- Le voyageur invité doit avoir un KYC vérifié pour être associé à un trajet (il scanne des colis). Il peut accepter l'invitation avant.
- Retrait d'un membre par la société. Il est détaché de ses trajets à venir (voir règle du porteur ci-dessous). Un voyageur peut aussi quitter l'équipe.
- Un voyageur peut appartenir à plusieurs sociétés. **Choix à valider.**

### Porteur d'un trajet
- Champ facultatif sur le trajet : l'identifiant du porteur, un membre accepté de la société créatrice, KYC vérifié.
- Association possible à la création ou après, tant que le trajet n'a pas commencé. Changement et retrait possibles dans les mêmes conditions. Interdit si un colis est déjà remis sur le trajet.
- Le porteur voit « mes trajets assignés », avec scan de remise et de livraison, et reçoit les notifications utiles au scan.
- Le contrôle d'accès des scans accepte le créateur OU le porteur. Chaque scan journalise l'auteur réel (le porteur) dans `tracking_events` et l'audit.
- La société garde la négociation, l'acceptation des réservations, l'annulation, les litiges et l'argent.

### Trajet sans porteur
- Réservable et payable. L'expéditeur voit « voyageur à confirmer ».
- Rappels à la société avant l'échéance de 48 h pour associer un porteur.
- **Sans porteur à l'échéance, le trajet n'est PAS annulé : la société devient elle-même le voyageur** (décision du propriétaire). Le compte de la société (créateur) fait alors les scans. L'expéditeur voit le nom de la société à la place de « voyageur à confirmer ». La société peut encore associer un porteur après, tant qu'aucune remise n'a été scannée.
- Changement de porteur après réservation : les expéditeurs concernés sont prévenus et peuvent annuler sans frais.

### Plafond de 3 par semaine
- S'applique à toute personne qui n'est pas une société, hors admin spécifique.
- Compte, sur une semaine (lundi à dimanche, Europe/Paris), les trajets créés par la personne et ceux où elle est porteur. La semaine se détermine sur la **date de départ**, pas la date de publication. Un trajet multi-étapes compte une étape pour un trajet.
- Vérifié à la création d'un trajet par un non-société, et à l'association d'un porteur. Au dépassement : refus avec message clair (RFC 7807).
- La limite mensuelle admin existante reste disponible comme réglage par utilisateur ; le plafond hebdomadaire s'ajoute. Qui des deux l'emporte en cas de cumul : voir « laissé au constructeur ».
- Un porteur qui se retire ou est détaché libère sa place de la semaine.

### Ce que voit l'expéditeur
- Nom de la société comme publieur, et nom du porteur dès qu'il est associé, sinon « voyageur à confirmer ».
- Notes et litiges : voir « laissé au constructeur ».

## Choix complémentaires (mes choix, issus de la relecture)

- **Entrée en vigueur du plafond.** Un drapeau d'activation et une date d'effet. Le plafond ne s'applique qu'aux créations et associations faites après cette date. Les trajets déjà publiés, réservés ou payés ne sont jamais touchés.
- **Pas d'annulation faute de porteur.** À l'échéance de 48 h sans porteur, la société devient le voyageur du trajet. Plus de remboursement ni de pénalité de note à gérer pour ce cas.
- **Quand le porteur est figé.** Dès qu'une remise est scannée sur le trajet, le porteur ne peut plus être changé pour ce trajet. Un membre retiré ou parti garde le droit de scanner la livraison des colis déjà remis, jusqu'à leur livraison. Avant toute remise, il est simplement détaché.
- **KYC du porteur.** Vérifié à l'association et à chaque scan (lecture du statut). S'il devient invalide, détachement automatique des trajets sans colis remis, notification à la société, qui doit en associer un autre.
- **Plafond hebdomadaire et limite mensuelle.** Les deux s'appliquent, la plus restrictive gagne, et le message de refus nomme celle qui bloque. Les deux comptes (semaine sur départ, mois sur publication) restent chacun avec leur référentiel.
- **Vie privée du porteur.** Il voit ce qu'il faut pour scanner (colis, points de remise et de livraison, prénom de l'expéditeur) sans aucun numéro de téléphone. Il est notifié de l'association, du retrait et de l'annulation du trajet.
- **Société qui perd le statut GP Pro.** Les membres restent en liens dormants, les trajets en cours avec porteur vont à leur terme, les nouveaux trajets de la société redeviennent soumis au plafond. Notification à la société et aux porteurs concernés.

## Lots proposés

1. Back : société reconnue, table des membres, invitation et acceptation, fiches assistant.
2. Back : porteur sur le trajet, accès des scans, notifications, délai de 48 h et annulation.
3. Back : plafond hebdomadaire et son mode de comptage.
4. App : « Mes voyageurs » pour la société, association à la création et après, vue « mes trajets assignés » pour le porteur, affichage expéditeur.
5. Admin : visibilité des sociétés, membres, porteurs, réglages.

Chaque lot : tests, couverture 90 %, PR jumelles back puis app.

## Laissé au constructeur

- Noms des colonnes, tables, endpoints et écrans, dans les conventions du dépôt.
- Le comptage exact de la semaine (limites de fuseau, brouillons publiés).
- Interaction entre le plafond hebdomadaire et la limite mensuelle admin : proposition, le plus restrictif des deux s'applique.
- Notes de livraison : proposition, la note va au profil de la société, avec le nom du porteur visible. Litiges : la société répond, le porteur est consulté.
- Migration des comptes existants qui publient déjà beaucoup : proposition, aucun changement automatique, revue manuelle en admin.
