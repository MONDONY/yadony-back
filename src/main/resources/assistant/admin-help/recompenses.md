---
id: recompenses
title: Régler le parrainage, les roues des récompenses et leur budget
category: argent
order: 115
summary: "La page Récompenses : parrainage, roue normale et roue en or (lots, objectifs, affichage, pays, arrêt immédiat), budget du mois et suivi des dépenses."
permission: REWARD_MANAGE
keywords: récompenses, récompense, parrainage, parrain, filleul, filleuls, code de bienvenue, solde offert, crédit offert, réduction sur les frais, remise sur les frais, frais offerts, budget, budget mensuel, budget des récompenses, alerte de budget, seuil d'alerte, plafond de filleuls, durée des codes, suivi des récompenses, coût du parrainage, roue, roue des récompenses, roue en or, arrêter la roue, lot, lots, probabilité, objectifs, chances, moments d'affichage, rappel, pays ouverts, statut juridique
routes:
  - path: /recompenses
    label: Ouvrir les récompenses
---
## À quoi ça sert

Quand un filleul inscrit avec un code de parrainage a son premier envoi livré, son parrain choisit une récompense : du **solde offert** ou un **code de réduction**. Le filleul, lui, reçoit un **code de bienvenue** dès qu'il saisit le code. La page **Récompenses** (menu **Argent**) règle ces gains, les deux **roues des récompenses**, et montre ce que tout cela coûte chaque mois.

## Étapes : régler le parrainage

1. Ouvrez [Récompenses](/recompenses), onglet **Parrainage**.
2. Réglez :
   - le montant du **solde offert**, entre 0,50 € et 50 € ;
   - le **type de réduction** : sur les frais Yadony ou sur le prix (voir plus bas) ;
   - le pourcentage du **parrain** et celui du **filleul** ;
   - la **durée des codes**, de 1 à 24 mois ;
   - le **plafond de filleuls récompensés** par parrain, de 1 à 500.
3. Enregistrez. Une valeur hors limites est refusée et le champ concerné est indiqué.

Chaque changement est inscrit dans le journal d'[audit](/aide/audit), avec l'ancienne et la nouvelle valeur.

## Réduction sur les frais ou sur le prix

- **Sur les frais Yadony** : le pourcentage s'applique à la commission seulement, de 1 à 100 %. Exemple : sur 10 € de frais, une réduction de 80 % retire 8 €, il reste 2 €.
- **Sur le prix** : le pourcentage s'applique au prix total payé, de 1 à 20 %, sans jamais retirer plus que la commission. Avec des frais de 5 %, une réduction de 5 % du prix efface donc tous les frais.

Dans les deux cas, le voyageur reçoit son montant entier : Yadony gagne moins.

> **Bon à savoir :** quand une grille de [tarification](/aide/tarification) est en vigueur, ses **frais minimum** s'appliquent encore après la réduction : sur un petit envoi, le gain réel peut être plus faible. Une réduction qui ramène les frais à zéro (100 % des frais, ou une réduction sur le prix qui couvre la commission) échappe au minimum.

## Le solde offert

Il ne se retire pas et ne paie pas un envoi. Il paie seulement les **frais Yadony des colis réglés en espèces**.

## Le plafond de filleuls

Un parrain est récompensé jusqu'au nombre de filleuls réglé. Au-delà, ses filleuls gardent leur code de bienvenue, mais il ne gagne plus rien pour eux. Relever le plafond ensuite ne rattrape pas les filleuls déjà passés.

## Suivre le budget

L'onglet **Budget et suivi** montre, pour un mois (heure de Paris) :

- le **budget consommé**, parrainage et roues réunis : les soldes offerts, plus les frais abandonnés par les codes utilisés ;
- les **codes créés** et les **codes utilisés** ;
- les **filleuls inscrits** et ceux dont le **premier envoi a été livré**, y compris ceux au-delà du plafond.

Un code compte quand il est utilisé, pour les frais réellement abandonnés, et plus du tout s'il est rendu après une annulation.

Le budget mensuel est facultatif. S'il est rempli, une [alerte](/aide/alertes) est créée au **seuil d'alerte**, puis à 100 %, une seule fois par mois pour chaque seuil.

> **Attention :** le budget borne seulement le solde de la roue. Un lot en solde au-dessus du reste du mois n'est plus proposé. Le parrainage et les codes continuent au-delà. Pour les réduire, baissez montants, probabilités ou plafond de filleuls.

Si un budget est réglé et que la dépense du mois est incalculable (taux de change absent), la roue ne donne plus de solde et une alerte est créée chaque jour.

## Régler les roues

La roue est gratuite et éteinte au départ. Chaque onglet s'enregistre à part. Le nombre de chances, l'attente et la durée des chances valent pour les prochaines séries seulement ; les lots, probabilités, validité des codes, gains maximum et âge s'appliquent dès le tour suivant.

- **Roue normale** et **Roue en or** : chances par série, gains maximum par mois, âge, lots. « Perdu » complète le total. L'app affiche les probabilités telles quelles.
- **Objectifs** : ce qui donne des chances. Pour un trajet, c'est le premier colis confirmé, pas la création. La roue en or s'ouvre avec un colis livré ou le premier colis livré d'un filleul.
- **Affichage** : les moments où la fenêtre s'ouvre, le maximum par jour et la pause après plusieurs « Plus tard ». Ces limites ne font perdre aucune chance.

Pendant un **litige** ou une **contestation bancaire**, les chances en or du colis sont gelées, puis rendues si la livraison est maintenue ou la contestation gagnée, annulées sinon.

Un litige clos par un remboursement à l'expéditeur, même en partie, annule ces chances et désactive le code gagné avec elles. Un colis annulé, ou remboursé depuis son paiement, perd aussi chances et code de la roue normale. Un envoi qui utilise déjà le code garde sa remise ; un solde gagné n'est jamais repris. Une contestation bancaire perdue ne désactive pas un code déjà gagné.

Le **rappel** « roue prête » est choisi par chaque personne dans l'app, éteint au départ : une notification au plus par attente, en journée.

## Pays et arrêt immédiat

Chaque pays montre son statut juridique : **Ouverte**, **À vérifier** ou **Autorisation requise**. N'ouvrez les deux derniers qu'après l'avis du juriste. L'indicatif du numéro vérifié décide.

**Arrêter immédiatement** ferme une roue pour tous, sans **Enregistrer**. Les chances restent jusqu'à leur expiration, et « Mes récompenses » reste visible.

> **Attention :** après le premier gain, code ou solde, donc dès la roue normale, ne revenez jamais à une ancienne version du serveur. Elle ne sait lire ni ces codes ni ces soldes : les écrans concernés tomberaient en erreur. Arrêtez plutôt la roue.

## Bon à savoir

> **Bon à savoir :** un changement ne vaut que pour la suite. Les codes déjà créés gardent leur pourcentage et leur date de fin, et une récompense déjà débloquée garde les conditions de ce jour-là, même pas encore choisie.

Pour une campagne ouverte à tous, utilisez plutôt un [code promo](/aide/codes-promo) ou un [code de recharge](/aide/codes-recharge).

## Qui peut le faire

Il faut la permission REWARD_MANAGE (Super admin et Admin, jamais le Support).
