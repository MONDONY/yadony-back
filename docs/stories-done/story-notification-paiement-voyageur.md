# Story — Push « Transport payé » au voyageur après le paiement carte d'un accord (Backend)

**Date:** 2026-12-15
**Status:** ✅ Complète

## Résumé
Recette staging du 15/12 : quand l'expéditeur paie par carte le prix convenu dans le fil d'un trajet (colis ordinaire négocié ou achat en ligne), le voyageur ne recevait aucune push et son fil ouvert restait sur « Paiement ». Il reçoit désormais une seule push « Transport payé », qui ouvre et rafraîchit son fil.

## Fichiers créés
- `notifications/BidNegotiationPaymentNotificationListener.java` — écoute `BidCreatedEvent` marqué négocié, envoie « Transport payé » au voyageur.
- `test/.../notifications/BidNegotiationPaymentNotificationListenerTest.java` — unitaire du listener.

## Fichiers modifiés
- `matching/events/BidCreatedEvent.java` — drapeau `negotiated`, toujours explicite (le constructeur à 7 arguments, sans appelant en prod, est retiré ; les tests passent `false`).
- `notifications/NotificationDeeplink.java` — `bid_negotiation_message` et `bid_negotiation_expired` portent le lien `yadony://bids/{id}/negotiation` (même route que le résolveur de l'app ; lignes créées à partir de maintenant).
- `payments/PaymentService.java` — `promoteBid` pose `negotiated = bid.negotiatedGrossEur != null`.
- `notifications/NotificationDispatcher.java` — `onBidCreated` n'envoie plus « Nouvelle demande d'envoi » pour un prix négocié.
- `notifications/NotificationTypes.java` — type effectif `BID_NEGOTIATION_PAYMENT_RECEIVED` pour `bid_negotiation_message` + `event=PAYMENT_RECEIVED`.
- `notifications/NotificationPrefsService.java` — ce type effectif est toujours actif (argent).
- `notifications/NotificationTexts.java`, `i18n/messages_{fr,en}.properties` — `notification.bid-negotiation-payment-received.{title,body}`.
- Tests : `NotificationDispatcherTest`, `NotificationTypesTest`, `NotificationPrefsClassificationTest`, `NotificationTextsTest`, `NotificationDeeplinkTest`, `FcmServiceTest`, `PaymentServiceTest`, `BidNegotiationShoppingIT` (capture bouchonnée : aucun appel Stripe réel), et les appels de `BidCreatedEvent` des tests existants (`false` explicite).

## Comment ça fonctionne (pour la maintenance)

### Vue d'ensemble du flux
1. Accord carte dans le fil (`BidNegotiationService.accept`) : colis `AWAITING_PAYMENT`, `negotiated_gross_eur` posé.
2. L'expéditeur paie (`POST /bids/{id}/negotiation/checkout`, feuille Stripe), puis l'app confirme (`POST /bids/{id}/confirm-payment`). Le webhook `amount_capturable_updated` peut arriver avant, après ou jamais (staging).
3. Le premier des deux promeut le colis `AWAITING_PAYMENT → PAYMENT_ESCROWED` (`PaymentService.promoteBid`, UPDATE conditionnel) et publie `BidCreatedEvent(negotiated = true)`.
4. Après commit, `BidNegotiationPaymentNotificationListener` (async, `REQUIRES_NEW`) appelle `NotificationDispatcher.notifyUser(voyageur, …)` : feed + push.

### Texte et données de la push
- FR : « Transport payé » / « L'expéditeur a payé le transport. Ouvrez le colis pour la suite. »
- EN : « Transport paid » / « The sender paid for the transport. Open the parcel to continue. »
- « Transport payé » et non « Paiement reçu » : l'argent reste en séquestre, le voyageur n'est payé qu'au versement (`PAYMENT_RELEASED`, `BANK_PAYOUT_PAID`). Le corps renvoie au colis : un colis ordinaire négocié payé reste `PAYMENT_ESCROWED` et attend l'acceptation du voyageur, et rien ne le relance ensuite.
- Données : `{type: bid_negotiation_message, bidId, event: PAYMENT_RECEIVED}` (+ `notificationId`). L'app ouvre le fil au tap (`/bids/{id}/negotiation`, d'où « Voir le colis ») et relit le fil ouvert à toute push portant son `bidId` (app #956). Aucun changement côté app.

### Events Spring publiés / écoutés
- `BidCreatedEvent` (matching/events) publié par `PaymentService.promoteBid` → écouté par `BidNegotiationPaymentNotificationListener` (négocié) et `NotificationDispatcher.onBidCreated` (prix ferme), plus les écouteurs existants (automatisation, acceptation auto d'un achat en ligne, métriques, conversation).

### Logique métier critique
- **Pourquoi pas `PaymentEscrowReadyEvent`** : `confirmBidPayment` passe le paiement en séquestre sans le publier ; le webhook qui suit trouve le paiement déjà en séquestre et ne publie rien. Sur le chemin de l'app (et en staging sans webhook), cet événement ne part jamais.
- **Une seule push** : unicité tenue en amont par l'UPDATE conditionnel de la promotion (seul le gagnant publie), comme `markEscrowIfPending` pour le mobile money. Le dispatcher ne double plus avec « Nouvelle demande d'envoi ».
- **Type effectif** : les règles du serveur (réglages, plafond de 10/jour, délai de calme de 5 min du fil, e-mail) suivent `BID_NEGOTIATION_PAYMENT_RECEIVED`, toujours actif ; le délai de calme ouvert par le message d'accord aurait sinon avalé la push. La nuit (22 h – 8 h locale) reste respectée : la push part au récapitulatif du matin, la ligne est dans le feed.
- **Vie privée** : ni montant, ni nom, ni adresse dans le texte.

### Pièges et points d'attention
- Mobile money : déjà couvert par `MOBILE_MONEY_PAYMENT_CONFIRMED` (porte `bidId`, relit le fil ouvert). Espèces : `CashBidCreatedEvent`, hors périmètre.
- La négociation d'une demande de colis (`requests/`, fil `negotiations/{threadId}`) n'est pas concernée.
- Un colis ordinaire négocié reste `PAYMENT_ESCROWED` : le voyageur l'accepte depuis le colis (« Voir le colis » dans le fil). Aucune relance n'existe pour cet état : sans réponse, le colis tombe à la date limite de dépôt et l'expéditeur est remboursé. Un achat en ligne consenti est accepté automatiquement (`ShoppingAutoAcceptListener`).
- La nuit (22 h – 8 h locale), la push est retenue : le fil ouvert ne se relit pas avant le retour au premier plan ou le matin (décision du propriétaire : accepté).
- Tests d'intégration : l'acceptation automatique déclenche la capture (`EscrowCaptureService`, qui lit Stripe par l'API statique, hors `StripeGateway`) ; `BidNegotiationShoppingIT` la bouchonne.

## Critères d'acceptation couverts
- [x] Paiement carte d'un accord (ordinaire ou achat en ligne) → une push « Transport payé » au voyageur, jamais à l'expéditeur.
- [x] Titre et corps FR/EN selon la langue du voyageur, sans montant, nom ni adresse.
- [x] Données `type`, `bidId`, `event=PAYMENT_RECEIVED`.
- [x] Rejeu (confirmation rejouée, webhook après confirmation) : rien de plus.
- [x] Voyageur sans jeton FCM : aucune erreur, la ligne reste dans le feed.

## Tests
- Tests ciblés (la CI rejoue la suite complète) : `BidNegotiationPaymentNotificationListenerTest`, `NotificationDispatcherTest`, `NotificationTypesTest`, `NotificationPrefsClassificationTest`, `NotificationTextsTest`, `FcmServiceTest`, `PaymentServiceTest`, `BidNegotiationShoppingIT` et voisins.

## Décisions techniques
- Déclencheur `BidCreatedEvent` + drapeau plutôt qu'un nouveau `PaymentEscrowReadyEvent` publié par `confirmBidPayment` : aucun changement du chemin de paiement (verrous, versement de rattrapage, métriques), et l'événement porte déjà voyageur et colis, sans lecture de `matching/` depuis `notifications/`.
- Type de push existant (`bid_negotiation_message`) avec type effectif côté serveur, sur le modèle de la relance KYC : l'app publiée l'ouvre déjà ; un nouveau type aurait donné une notification inerte au tap.
