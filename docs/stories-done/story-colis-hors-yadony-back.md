# Story colis hors Yadony, lot 1 (Backend)

**Date:** 2026-12-06
**Status:** ✅ Complète (côté back ; drapeau éteint en production)

## Résumé
Tout voyageur peut enregistrer, sur un de ses trajets, un colis confié hors Yadony (photo, poids, nature, nom et téléphone de l'expéditeur et du destinataire). Le colis vit dans sa propre table, sans offre, sans paiement ni commission : il compte dans les kilos du trajet, avance par étapes (remis au voyageur, arrivé, livré, rendu, annulé), se suit par un lien public `/c/{jeton}` (sans code de retrait), se rattache par téléphone vérifié aux comptes Yadony de l'expéditeur et du destinataire, pose une question bloquante « Avez-vous livré ? » 24 h après l'arrivée, et s'anonymise 12 mois après sa clôture. Tout est derrière `YADONY_EXTERNAL_PARCELS_ENABLED` (éteint par défaut).

## Fichiers créés
Paquet `externalparcels/` (une feature = un paquet ; aucun service d'un autre paquet n'est injecté, tout passe par des ports et des événements) :
- `ExternalParcelEntity`, `ExternalParcelEventEntity`, `ExternalParcelStatus`, `ExternalParcelEventType`, `ExternalParcelRepository`, `ExternalParcelEventRepository` : le colis (noms et téléphones chiffrés, clés de rattachement HMAC, jeton public chiffré + empreinte) et son historique d'étapes.
- `ExternalParcelService`, `ExternalParcelController`, `dto/*` : création, liste du trajet, partage, photo, étapes unitaires et par lot, réponse à la question de livraison.
- `ExternalParcelTimeline`, `ExternalParcelTokens`, `ExternalParcelTrackingNumberRegistry` : étapes lisibles, jeton de 32 octets et empreinte, unicité du numéro `DON-` avec les offres.
- `ExternalParcelPageController` + `templates/external/tracking.html` : page publique `/c/{jeton}` (410 identique pour jeton inconnu, mal formé, colis supprimé ou anonymisé).
- `ExternalParcelLinker`, `ExternalParcelCatchUpListener`, `MyExternalParcelsService`, `MyExternalParcelsController` : rattachement par téléphone de confiance (rattrapage automatique et « Ajouter à mes colis » par numéro de suivi), liste « mes colis hors Yadony ».
- `ExternalDeliveryQuestionScheduler`, `PendingExternalQuestionsAdapter`, `events/*`, `TripArrivedListener`, `TripHandoverBatchListener` : question de livraison, relance push, lots du trajet.
- `ExternalParcelClosing` : instant de clôture d'un colis, source unique de la fenêtre de rattachement et de la rétention.
- `ExternalParcelRetentionJob` : anonymisation quotidienne (cette tâche).
- `port/TripPort`, `port/PhonePort` : ce que le paquet lit des trajets et des téléphones ; implémentés dans `matching/` (`ExternalParcelTripAdapter`, `reception/ExternalParcelPhoneAdapter`), `matching/port/ExternalParcelCounts` (compteurs de la fiche du trajet).
- `notifications/ExternalParcelStepNotificationListener`, `ExternalDeliveryQuestionNotificationListener` : push aux comptes rattachés et à l'équipe du trajet.
- `tracking/declaration/PendingExternalQuestions` : port lu par la liste « à confirmer ».
- Migrations `V421__external_parcels.sql`, `V422__external_parcels_user_indexes.sql`, `V423__external_parcels_delivery_question_notified.sql`, `V424__external_parcels_anonymizable.sql`.
- Fiches assistant `assistant/kb/{fr,en}/colis-hors-yadony.md` (même `id`, aucune route : les écrans de l'app ne sont pas construits).

## Fichiers modifiés
- `matching/AnnouncementService`, `TripCapacity`, `AnnouncementDetailResponse`, `AnnouncementRepository` : kilos pris par les colis hors Yadony, compteurs sur le détail du trajet, annulation du trajet refusée tant que des colis ne sont ni livrés ni rendus, requête `findIdsByTravelerOrCarrierAmong` (trajets du compte parmi des candidats).
- `matching/BidService`, `BidTrackingNumberRegistry`, `common/tracking/TrackingNumberAllocator` : générateur partagé des numéros `DON-`.
- `tracking/declaration/PendingConfirmationsService`, `PendingConfirmationDto` : kind `ASK_EXTERNAL_DELIVERY` (sans `bidId` ni `declarationId`, avec `externalParcelId`), appel isolé par un `try/catch`.
- `tracking/ArrivalBatchService`, `HandoverBatchService`, `events/TripHandoverBatchEvent` : lots d'arrivée et de remise vus par le paquet des colis hors Yadony.
- `notifications/NotificationTypes`, `NotificationDeeplink`, `NotificationTexts`, `NotificationPrefsService`, `ratelimit/RateLimitRule`, `config/SecurityConfig` (`/c/*` public), `application.yml`, `application-test.yml`, `messages_fr/en.properties`.
- Tâche 10 : `ExternalParcelEntity.anonymize`, `ExternalParcelService.share` (410 après anonymisation), `MyExternalParcelsService` (clôture déléguée à `ExternalParcelClosing`), `PendingExternalQuestionsAdapter` et `TripPort` (lecture inversée), `ExternalParcelRepository` (candidats à la rétention, trajets ayant une question due).

## Comment ça fonctionne (pour la maintenance)

### Vue d'ensemble du flux
1. **Création** : `POST /announcements/{id}/external-parcels`. Droits d'abord (`TripPort.assertCanAct`, côté départ : créateur, porteur ou magasinier du magasin de départ), puis verrou du trajet, contrôle d'éligibilité (ACTIVE, FULL, IN_PROGRESS, pas de trajet au m³ ni dédié), plafond de 50 colis, photo `external_parcels/{trajet}/…`, nature, téléphones convertis en E.164 (indicatif du départ pour l'expéditeur, de l'arrivée pour le destinataire), kilos pris sous le même verrou (422 `weight-exceeds-capacity` avec les kilos restants). Un créateur ou un porteur a le colis en main (`WITH_TRAVELER`), un magasinier le reçoit au magasin (`AT_DEPARTURE_STORE`). Une ligne d'étape `CREATED` et un audit `CREATED` sont écrits.
2. **Partage** : `GET /external-parcels/{id}/share` rend le lien `/c/{jeton}`, le lien de l'app, deux messages prêts (expéditeur, destinataire à l'arrivée) dans la langue de la requête et les deux téléphones. Yadony n'envoie aucun SMS : le voyageur envoie par WhatsApp, SMS ou copie, depuis son propre téléphone.
3. **Étapes** : `handover`, `arrive`, `deliver` (« J'ai livré »), `return`, `cancel`, et les lots du trajet (remise au voyageur, arrivée du trajet). Chaque étape verrouille d'abord la ligne du colis, puis (si des kilos reviennent) le trajet ; écrit une ligne d'étape et un audit ; publie `ExternalParcelStepEvent` si un compte est rattaché.
4. **Arrivée** : `ARRIVED` fixe `delivery_question_due_at` à l'arrivée + 24 h (`deliveryQuestionDelay`). La tâche toutes les 15 minutes ne lit que les colis arrivés dont l'échéance est passée, publie `ExternalDeliveryQuestionEvent` (push au créateur et au porteur, jamais au magasinier) et note `delivery_question_notified_at`.
5. **Liste « à confirmer »** : `GET /me/pending-confirmations` ajoute des lignes `ASK_EXTERNAL_DELIVERY`. Réponse : `POST /external-parcels/{id}/delivery-answer` (`DELIVERED`, `NOT_YET` qui repousse l'échéance de 24 h, `RETURNED`).
6. **Rattachement** : à l'inscription ou à l'ajout d'un numéro vérifié, `ExternalParcelCatchUpListener` rattache les colis ouverts de moins de 30 jours dont la clé téléphone égale celle du numéro de confiance du compte. `POST /me/external-parcels/claim` rattache par numéro `DON-…` seulement si le téléphone vérifié correspond ; tout refus rend le même 403 `external-parcel-not-yours`. `GET /me/external-parcels` liste les colis rattachés.
7. **Page publique** : `GET /c/{jeton}` (sans compte) : étapes, trajet, lieu de retrait, photo présignée 1 h, prénom du destinataire. En-têtes `no-store`, `noindex`, `no-referrer`. Limite de débit par IP.
8. **Anonymisation** : `ExternalParcelRetentionJob` (3 h 30 UTC) : colis `DELIVERED`, `RETURNED` ou `CANCELLED` clos depuis plus de `retention` (365 jours) : suppression de l'objet photo dans le stockage, puis noms, téléphones, clés de rattachement, comptes rattachés, jeton chiffré et clé de photo mis à nul, `anonymized_at` posé, audit `ANONYMIZED`. La page et le partage répondent 410.

### Points d'entrée API
- `POST /announcements/{id}/external-parcels` (équipe du départ), `GET /announcements/{id}/external-parcels` (équipe du trajet).
- `POST /external-parcels/photos` (multipart), `GET /external-parcels/{id}/share`.
- `POST /external-parcels/{id}/handover|arrive|deliver|return|cancel`, `POST /external-parcels/{id}/delivery-answer` (créateur du trajet ou porteur).
- `GET /me/external-parcels`, `POST /me/external-parcels/claim` (limite 20 par compte).
- `GET /c/{jeton}` (public, 60 par 10 minutes par IP).
- Tous répondent 404 `feature-disabled` drapeau éteint, sauf `/c/{jeton}` (404 aussi) ; la liste « à confirmer » garde son propre drapeau côté déclarations.

### Entités JPA impliquées
- `ExternalParcelEntity` → `external_parcels` : `tracking_number` unique parmi les colis vivants (et partagé avec les offres par `TrackingNumberAllocator`), `public_token_enc` (chiffré, nullable depuis V424) et `public_token_hash` (unique, reste après anonymisation), `photo_key` (nullable depuis V424), `*_name_enc`, `*_phone_enc`, `*_phone_key`, `sender_user_id`, `recipient_user_id`, `status`, `arrived_at`, `delivered_at`, `delivery_question_due_at`, `delivery_question_notified_at`, `anonymized_at`. Soft delete (`@Where deleted_at IS NULL`).
- `ExternalParcelEventEntity` → `external_parcel_events` : une ligne par étape (type, acteur, magasin, instant). Jamais supprimée : elle porte l'instant de clôture.

### Logique métier critique
- **Aucun argent** : table à part, aucun chemin vers paiement, commission, remboursement, litige, DAC7. Le choix de la table séparée (plutôt qu'une offre marquée) interdit un oubli qui toucherait l'argent.
- **Pas de code de retrait** : « J'ai livré » puis question bloquante 24 h après l'arrivée (« Livré », « Pas encore », « Rendu à l'expéditeur »).
- **Kilos** : déduits de `availableKg` sous le verrou du trajet ; trajet en kilos libres : rien n'est déduit ; trajet dédié ou au m³ : refusé.
- **Rattachement** : jamais sur le numéro de suivi seul, toujours sur le numéro de téléphone de confiance (SMS Firebase ou numéro déclaré validé par Yadony), comparé par clé HMAC sans déchiffrer. Un côté déjà rattaché n'est jamais réécrit. Fenêtre de « Ajouter à mes colis » : colis créé depuis moins de 90 jours et ouvert, ou clos depuis moins de 30 jours ; le rattrapage automatique est plus strict (ouverts, moins de 30 jours). Un numéro réattribué à un autre titulaire ne retrouve donc pas les colis de l'ancien.
- **Instant de clôture** (`ExternalParcelClosing`) : dernière étape `DELIVERED`/`RETURNED`/`CANCELLED`, à défaut `delivered_at`, à défaut `updated_at`. Pas `updated_at` d'abord : un rattachement le ferait avancer et prolongerait les délais. La fenêtre de rattachement et la rétention lisent la même source.
- **Rétention** : tourne même drapeau éteint (des données déjà écrites restent soumises au délai). Lecture des candidats par identifiant croissant, par pages de 200, préfiltrée par `created_at < seuil` (un colis ne se clôt jamais avant sa création) ; l'instant exact est calculé par `ExternalParcelClosing`. Chaque colis dans sa transaction `REQUIRES_NEW`, sous le verrou de sa ligne ; l'objet photo est supprimé avant l'écriture : un échec du stockage laisse le colis intact (repris au passage suivant), un échec d'écriture après suppression est repris le lendemain (supprimer un objet absent ne coûte rien).
- **Partage après anonymisation** : 410 `external-parcel-anonymized`, jamais un lien `/c/null`.
- **Lecture inversée des questions dues** : d'abord les trajets qui ont un colis arrivé à échéance (petit ensemble, index partiel `idx_external_parcels_delivery_question_due`), puis ceux de ces trajets que le compte a créés ou porte (`TripPort.announcementIdsOfCreatorOrCarrier(userId, candidats)`), puis les colis, plafonnés à 100. Plus jamais tous les trajets du compte.
- **Isolement** : `PendingConfirmationsService` appelle les questions hors Yadony dans un `try/catch` (ERROR + liste des déclarations seules) : une panne côté colis hors Yadony ne casse pas la fenêtre bloquante existante.

### Events Spring publiés / écoutés
- `ExternalParcelStepEvent` (publié par `ExternalParcelService`) → `ExternalParcelStepNotificationListener` : push aux comptes rattachés, texte sans nom ni téléphone.
- `ExternalDeliveryQuestionEvent` (publié par le scheduler) → `ExternalDeliveryQuestionNotificationListener` : push `EXTERNAL_DELIVERY_QUESTION` (deeplink `traveler/{trajet}`) au créateur et au porteur.
- `TripArrivedEvent` (paquet `tracking/`) → `TripArrivedListener` : arrivée de tous les colis hors Yadony du trajet ; `TripHandoverBatchEvent` → `TripHandoverBatchListener` : remise au voyageur par lot.
- `UserRegisteredEvent` et `UserPhoneAttachedEvent` (paquet `auth/`) → `ExternalParcelCatchUpListener` : rattrapage du compte.

### Pièges et points d'attention
- **Ordre des verrous** : la ligne du colis d'abord (`findByIdForUpdate`, UPDATE neutre compatible H2), puis le trajet (seulement quand des kilos reviennent). La création verrouille le trajet seul ; les lots verrouillent leurs colis par identifiant croissant, jamais le trajet.
- **Chiffrement** : noms, téléphones et jeton passent par `EncryptedStringConverter`. Jamais dans l'audit ni dans les journaux (l'audit `ANONYMIZED` ne porte que numéro, statut et si la photo a été supprimée).
- **V424** rend `photo_key` et `public_token_enc` nullables ; l'entité n'a plus `updatable = false` sur le jeton. Toute lecture de ces champs doit tolérer le nul (`MyExternalParcelsService`, `ExternalParcelService.toResponse` et la page le font via `anonymized_at`).
- **Plafond de 50 colis par trajet** : vaut pour l'API ; des lignes insérées en SQL (jeu d'essai de la rétention) le contournent.
- **Un seul Postgres embarqué** pour les IT (`ExternalDeliveryQuestionIT`, `ExternalParcelRetentionJobTest`, `ExternalParcelLinkingIT`, `ExternalParcelCreationConcurrencyIT`) : schéma validé par Hibernate, donc toute colonne ajoutée sans migration casse ces tests.
- Cron : `yadony.external-parcels.cron` (questions, 15 min) et `yadony.external-parcels.retention-cron` (anonymisation) ; `"-"` en profil test.

## Critères d'acceptation couverts
- [x] Un voyageur enregistre un colis hors Yadony sur son trajet (photo, poids, nature, deux contacts) : `ExternalParcelService.create`, 422 explicites, kilos pris sous verrou.
- [x] Le colis compte dans les kilos du trajet et refuse un poids qui dépasse : `TripPort.reserveKg` / `releaseKg`.
- [x] Aucun code de retrait, aucun paiement : « J'ai livré » puis question bloquante 24 h après l'arrivée, avec « Pas encore » qui la repousse de 24 h.
- [x] Expéditeur et destinataire suivent le colis par un lien public sans nom complet ni téléphone : page `/c/{jeton}` et 410 identique pour tout jeton inconnu.
- [x] Ils retrouvent le colis dans l'app seulement si leur téléphone vérifié correspond : rattrapage et « Ajouter à mes colis », refus unique 403.
- [x] Téléphones, noms et photo anonymisés 12 mois après livraison, retour ou annulation ; numéro de suivi, étapes et audit conservés : `ExternalParcelRetentionJob`, 410 sur la page et le partage.
- [x] Drapeau éteint par défaut : 404 `feature-disabled` sur les points d'accès.
- [x] Fiches assistant FR et EN (même `id`) : `colis-hors-yadony`.

## Tests
- `./mvnw test jacoco:report` (06/12/2026, suite complète, 2 h 14) → 20 255 tests, 0 échec, 0 erreur, 7 ignorés (déjà ignorés avant cette story), BUILD SUCCESS.
- Couverture JaCoCo (instructions) : **96,39 % globale** (branches 87,72 %, lignes 96,85 %) ; paquet `externalparcels` : **96,19 %** (branches 80,62 %, lignes 95,15 %), `ExternalParcelRetentionJob` 93,4 %. Rapport : `target/site/jacoco/index.html`.
- Tests ajoutés ou modifiés dans cette tâche : `ExternalParcelRetentionJobTest` (IT Postgres : anonymisation à 366 jours avec numéro de suivi et étapes conservés, colis récents intacts, instant de clôture et non `updated_at`, colis ouverts jamais touchés, repli sans ligne d'étape, idempotence, panne du stockage puis reprise, lecture par pages sur plus de 200 colis, 410 de la page et du partage), `PendingExternalQuestionsAdapterTest` (lecture inversée), `ExternalParcelTripAdapterTest` (candidats), `PendingConfirmationsServiceTest` (isolement et ERROR), `ExternalDeliveryQuestionIT` (422 et 400 en `application/problem+json`).

## Décisions techniques
- **Table à part plutôt qu'une offre marquée** (A contre B du design) : aucun chemin d'argent ne peut toucher le colis ; coût : réécrire kilos, étapes, rattachement.
- **V424 (colonnes nullables) plutôt qu'une valeur vide** pour la photo et le jeton : un nul est sans ambiguïté, et la lecture existante testait déjà « vide ou nul ». Le jeton est effacé (c'est un identifiant d'accès), son empreinte reste pour que la page réponde 410 plutôt que 404.
- **Comptes rattachés effacés** (`sender_user_id`, `recipient_user_id`) : lien personnel inutile une fois le colis anonymisé ; « Mes colis » l'excluait déjà.
- **Rétention sans drapeau** : un drapeau éteint après coup ne doit pas suspendre l'effacement.
- **Lecture par pages avec préfiltre de création** plutôt qu'une sous-requête SQL de clôture : la règle de clôture reste écrite une seule fois (`ExternalParcelClosing`).
- **Partage après anonymisation : 410** (même famille que la page) plutôt que 404, pour dire au client que le colis a existé et que son lien est périmé.
- **Lecture inversée** des questions dues : le coût est proportionnel au nombre de colis en attente de réponse, pas au nombre de trajets du compte. Risque connu : tous les colis arrivés et non répondus du système sont lus (identifiants de trajet seuls) à chaque ouverture de la liste ; à surveiller si les réponses tardent massivement.
- **Pas de SMS Yadony** dans ce lot (lot 3, payants) : le voyageur partage depuis son téléphone.

## Reste à faire hors back
- **yadony-web** : règle `_redirects` pour `/c/*` (le lien public est servi par le back ; le site doit le laisser passer ou le rediriger vers le back).
- **App** : enregistrer le lien `yadony://external-parcel?token=` (ouverture depuis la page publique).
- **App** : traiter le kind `ASK_EXTERNAL_DELIVERY` de la liste « à confirmer » (avec `externalParcelId`, sans `bidId`) **avant** d'allumer le drapeau, sinon la fenêtre bloquante recevrait une ligne qu'elle ne sait pas afficher.
- **Question produit** : jusqu'à 50 pushes par trajet toutes les 24 h tant que des colis arrivés restent sans réponse (un push par colis et par échéance) ; décider s'il faut regrouper par trajet.
- Lot 2 (écrans de l'app), lot 3 (Yadony Pro web, comptoir, SMS payants), lot 4 (essai de l'abonnement) : hors de cette story.
