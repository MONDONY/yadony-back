# Shopping lot 4 : espèces à la livraison et fin du délai (Backend)

**Date:** 2026-12-16
**Status:** ✅ Complète côté back. La PR app jumelle vient après. Shopping éteint en production (`YADONY_SHOPPING_ENABLED`) et espèces fermées par défaut : rien n'est visible tant qu'on ne les allume pas.

## Résumé
Une commande en ligne (Shopping) peut se proposer avec le transport payé **en espèces à la livraison**, si le trajet accepte les espèces et si l'interrupteur `YADONY_SHOPPING_CASH_ALLOWED` est ouvert. Le voyageur le sait avant d'accepter. Il confirme le colis en réglant les frais de service, garde le colis tant qu'il n'est pas payé et encaisse le prix accordé auprès de la personne qui reçoit le colis. Celle-ci voit le montant à préparer. La date de livraison retenue est toujours la fin du délai de la boutique. Aucune migration.

## Décisions du propriétaire
- Espèces autorisées pour un achat en ligne, payées à la livraison. Le voyageur le sait avant d'accepter et garde le colis tant qu'il n'est pas payé.
- Risque « la personne qui reçoit refuse de payer » accepté : le voyageur le voit avant d'accepter.
- Commission rendue au voyageur si un colis payé en espèces à la livraison n'est jamais réclamé (question ouverte 2).
- Montant à préparer montré sur la page de suivi publique (question ouverte 5).
- Plus de date choisie : la fin du délai de la boutique, pour toutes les boutiques.
- Interrupteur des espèces **fermé par défaut** ; formulaire classique ouvert par défaut dans `application.yml`, fermé par défaut dans le workflow de production.

## Contrat (pour la PR app)
- `GET /config/shopping-enabled` : nouveau champ `cashAllowed` (booléen). **Absent = faux** pour l'app, qui ne propose alors pas les espèces.
- `GET /announcements/shopping-trips` : nouveau paramètre `includeCash` (faux par défaut). Vrai et interrupteur ouvert : les trajets payables seulement en espèces sont listés aussi, jamais vers un magasin d'arrivée. Sans le paramètre, la liste est celle du lot 3.
- `POST /announcements/{id}/bids/negotiation` avec `paymentMethod: CASH` et un bloc `shopping` :
  - accepté interrupteur ouvert ;
  - 422 `shopping-cash-not-allowed` si l'interrupteur est fermé, ou si le trajet a un magasin d'arrivée (un magasinier remettrait le colis, rien ne dit qu'il encaisse).
- Offre ferme (`POST /announcements/{id}/bids`) d'une commande en ligne en espèces : toujours 422 `shopping-cash-not-allowed`. Un colis `SHOPPING` + `CASH` + `PENDING` vient donc toujours d'un accord de prix.
- `POST /bids/{id}/negotiation/accept` : 422 `cash-not-accepted` si le trajet n'accepte plus les espèces, refusé avant tout changement d'état. Accord accepté : `PENDING`, `commissionDueBy` renseigné, jamais `AWAITING_PAYMENT`. Le voyageur règle les frais de service par le chemin existant `POST /bids/{id}/accept-with-commission` : `ACCEPTED`, ou 409 si le solde est insuffisant.
- Supplément de prix et modification du colis sur une commande en ligne payée en espèces à la livraison (revue finale, I1) :
  - supplément refusé en 422 `supplement-rail-unsupported`, détail `problem.supplement-rail-unsupported.cash-on-delivery`, sur la création comme sur le devis ; `supplementRequestAllowed` est faux ;
  - modification : les espèces sont retirées des moyens proposables (`BidAmendmentEligibility.offerableRails`). La carte ou Mobile Money restent possibles si le trajet les accepte. Une création en espèces reçoit 422 `amendment-rail-unavailable`.
  - Raison : l'expéditeur ne voit jamais le voyageur, et la personne qui reçoit le colis ne paie que le prix accordé.
- `GET /receptions` et `GET /receptions/{bidId}` (`ReceptionResponse`) : `cashDueAmount`, `cashDueCurrency`, renseignés pour un lien confirmé et un colis `ACCEPTED` à `ARRIVED` ; nuls sinon et chez un ancien back.
- Date de livraison : une date antérieure à la fin du délai (moins un jour de tolérance UTC) reçoit 422 `shopping-delivery-fixed`, quelle que soit la boutique, avec la propriété `deliveryDate` = la fin. `shopping-delivery-too-early` n'est plus émis. `deliveryDateMin` reste servi, pour l'affichage seulement.

## Comment ça fonctionne

### Parcours espèces
1. L'expéditeur propose en espèces : fil `NEGOTIATING`, aucun paiement.
2. Les push de proposition, de contre-offre et d'accord disent « en espèces à la livraison » juste après le montant (72 caractères au plus en FR et en EN).
3. Le voyageur donne son adresse de réception, puis accepte : `PENDING`, audit `BID_NEGOTIATION_ACCEPTED` avec `paymentMethod`, push « Réglez la commission ».
4. Le voyageur règle les frais de service (solde, sinon carte) : `ACCEPTED`. Sans règlement sous 24 h (au plus tard 12 h avant le jour du départ), l'accord est annulé par `BidTimeoutScheduler`, sans prélèvement.
5. L'adresse n'apparaît à l'expéditeur qu'en `ACCEPTED` : il commande alors chez le marchand.
6. À la livraison, la personne qui reçoit le colis vérifie le colis, remet l'argent, puis donne son code (`DeliveryConfirmedEvent`). Rien n'est versé par Yadony.

### Règles centrales
- `matching/CashOnDelivery` : `applies(bid)` = `SHOPPING` + `CASH`. `due(bid)` = prix accordé frais compris (`negotiatedGrossEur`), dans la devise du trajet, jamais converti, de `ACCEPTED` à `ARRIVED`.
- Page de suivi publique : encadré `cash-due-panel` « À remettre au voyageur » au-dessus du code, absent sans montant dû.
- DAC7 : une commande en ligne payée à la livraison est datée de sa livraison, pas de la réception du carton (scan `DEPART`), et n'est jamais listée « en cours ». Les colis ordinaires sont inchangés.
- Colis non réclamé (`ParcelUnclaimedEvent`, marqueur `cashOnDelivery`) :
  - textes dédiés, jamais « paiement libéré » ; le push au voyageur est neutre et n'annonce pas le remboursement ;
  - commission rendue par `BidCancelledCommissionRefundListener.onParcelUnclaimed` : colis relu, clé `wallet-refund-unclaimed-{bidId}`, carte remboursée par Stripe ;
  - si ce recrédit échoue après commit, `CommissionRefundRecoveryJob` le rejoue (fenêtre 1 h à 7 jours après `unclaimed_at`, colis pas livré, même clé) ;
  - un colis ordinaire en espèces garde sa commission.

### Interrupteurs et relais
| Variable | `application.yml` | Workflow staging | Workflow prod |
|---|---|---|---|
| `YADONY_SHOPPING_CASH_ALLOWED` | `false` | `vars… \|\| 'true'` | `vars… \|\| 'false'` |
| `YADONY_SHOPPING_CLASSIC_PATH_ENABLED` | `true` | `vars… \|\| 'true'` | `vars… \|\| 'false'` |

Avant ce lot, `YADONY_SHOPPING_CLASSIC_PATH_ENABLED` n'était relayé par aucun workflow : la variable posée dans GitHub restait sans effet. L'interrupteur des espèces ne compte qu'à la création (proposition, liste des trajets) : une discussion ou un accord en espèces déjà ouvert continue de vivre interrupteur fermé (test `cashAgreementSurvivesTheSwitchTurnedOff`).

### Événements
- `BidNegotiationMessagePostedEvent` gagne `cashOnDelivery` (posé par `BidNegotiationService.publishPosted`).
- `ParcelUnclaimedEvent` gagne `cashOnDelivery` (posé par `UnclaimedParcelScheduler`).

## Compatibilité
- **App 1190 et avant sur ce back** : `cashAllowed` et `includeCash` sont ignorés, donc pas d'espèces et la même liste qu'au lot 3. Une date choisie au calendrier avant la fin du délai d'une boutique rapide reçoit 422 `shopping-delivery-fixed` (la vue se relit) ; accepté en staging seulement.
- **Voyageur sur un ancien build** : il ne lit « en espèces à la livraison » que dans le push, pas dans le fil.
- **Nouvelle app sur un ancien back** : `cashAllowed` absent, espèces masquées.
- **Colis ordinaires** : textes, montants, commission, date fiscale et délais inchangés.

## Avant d'allumer en production
- **Espèces** : exiger une version minimale de l'app qui dit « espèces à la livraison » au voyageur, OU laisser `YADONY_SHOPPING_CASH_ALLOWED=false` (le défaut).
- **Formulaire classique** : `YADONY_SHOPPING_CLASSIC_PATH_ENABLED` est à `false` par défaut en prod (workflow).
- **CGU** : faire relire la mention du paiement en espèces à l'étranger, payé par un tiers à la livraison.
- La commission est rendue au voyageur si le colis n'est pas réclamé ; Yadony ne la récupère pas si le colis est retiré plus tard. Dans ce cas, le fichier DAC7 de l'année signale une anomalie `COMMISSION_UNKNOWN` sur l'opération (commission `REFUNDED`, donc nulle dans `Dac7ReportReadModel`) : effet de bord connu et accepté.
- La page de suivi publique montre le montant à préparer à quiconque a le lien, même si le destinataire n'a pas confirmé dans l'app.

## Pièges et points d'attention
- Un trajet carte + espèces avec magasin d'arrivée reste listé (par la carte) et sa fiche annonce les espèces, mais une proposition en espèces y reçoit 422 : l'app affiche un message (B5).
- Le push au voyageur montre son net, alors qu'il encaissera le brut (frais compris, qu'il a avancés) : c'est le fil de l'app (B6) qui montre le montant à encaisser.
- Les gabarits Thymeleaf : un commentaire HTML `<!-- -->` reste dans la page rendue. Utiliser `<!--/* */-->`.
- DAC7 : une commande payée à la livraison sans `delivered_at` est datée de sa dernière mise à jour et signalée « date estimée » (accepté).
- Commande en ligne payée par carte : une modification en espèces reste proposable si le trajet accepte les espèces. Pourtant, l'expéditeur ne voit jamais le voyageur. C'est antérieur à ce lot et hors de l'arbitrage I1, qui ne vise que SHOPPING + CASH : à trancher.

## Critères d'acceptation couverts
- [x] Proposition en espèces acceptée interrupteur ouvert, refusée fermé ou vers un magasin d'arrivée.
- [x] Accord en espèces : `PENDING`, frais de service à régler, adresse cachée jusqu'à `ACCEPTED`, refus si le trajet n'accepte plus les espèces.
- [x] Le voyageur le sait avant d'accepter : push de proposition, de contre-offre et d'accord.
- [x] La personne qui reçoit le colis voit le montant dû : `ReceptionResponse` et page de suivi.
- [x] DAC7 datée de la livraison ; colis non réclamé sans « paiement libéré » ; commission rendue et rattrapée.
- [x] Fin du délai pour toutes les boutiques ; `shopping-delivery-too-early` retiré.
- [x] Fiches assistant FR et EN alignées.

## Tests
- Ciblés en local, un seul mvnw ; la CI joue la suite complète. Couverture non mesurée en local (contrôlée par la CI).
- Classes créées : `CashOnDeliveryTest`.
- Classes modifiées :
  - shopping : `ShoppingGateAdapterValidationTest`, `ShoppingConfigControllerTest`, `ShoppingPropertiesTest`, `ShoppingBidCreationIT`, `ShoppingBidCreationHttpIT`, `ShoppingDeliveryWindowsTest` et les autres classes d'intégration shopping passées à la fin du délai ;
  - négociation et trajets : `BidNegotiationShoppingIT`, `ShoppingTripSearchIT`, `BidNegotiationServiceTest` ;
  - notifications : `BidNegotiationEventsListenerTest`, `NotificationTextsTest`, `NotificationDispatcherTest` ;
  - réception et suivi : `ReceptionServiceTest`, `RecipientControllerTrackingTest` ;
  - DAC7 et colis non réclamé : `Dac7ReportPostgresIT`, `UnclaimedParcelSchedulerTest`, `DestinataireAbsentRepositoryTest` ;
  - commission : `BidCancelledCommissionRefundListenerTest`, `CommissionRefundRecoveryJobTest` ;
  - fiches : `KnowledgeBaseFichesTest`.

## Décisions techniques
- **Marqueur porté par les événements** (`cashOnDelivery`), plutôt que d'injecter `BidRepository` dans `NotificationDispatcher`. Le listener qui rembourse relit toujours le colis : la décision d'argent ne dépend pas du marqueur.
- **Rattrapage du remboursement** : la clé idempotente du déclencheur est réutilisée. Avec le verrou du colis et la relecture du statut de commission dans `CashCommissionService`, il n'y a jamais de second recrédit.
- **Push « non réclamé » au voyageur neutre**, plutôt qu'un envoi après le remboursement, qui aurait demandé de déplacer la notification dans le listener de paiement.
