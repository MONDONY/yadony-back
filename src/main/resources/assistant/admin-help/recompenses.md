---
id: recompenses
title: Régler les récompenses de parrainage et suivre leur budget
category: argent
order: 115
summary: "La page Récompenses : montant du solde offert, réductions du parrain et du filleul, durée des codes, plafond de filleuls, budget du mois et suivi des dépenses."
permission: REWARD_MANAGE
keywords: récompenses, récompense, parrainage, parrain, filleul, filleuls, code de bienvenue, solde offert, crédit offert, réduction sur les frais, remise sur les frais, frais offerts, budget, budget mensuel, budget des récompenses, alerte de budget, seuil d'alerte, plafond de filleuls, durée des codes, suivi des récompenses, coût du parrainage
routes:
  - path: /recompenses
    label: Ouvrir les récompenses
---
## À quoi ça sert

Quand un filleul inscrit avec un code de parrainage a son premier envoi livré, son parrain choisit une récompense : du **solde offert** ou un **code de réduction**. Le filleul, lui, reçoit un **code de bienvenue** dès qu'il saisit le code. La page **Récompenses** (menu **Argent**) règle ces gains et montre ce qu'ils coûtent chaque mois.

## Étapes : changer les réglages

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

- **Sur les frais Yadony** : le pourcentage s'applique à la commission seulement, de 1 à 100 %. Exemple : un colis à 200 € avec 5 % de frais, soit 10 € ; une réduction de 80 % des frais retire 8 €, il reste 2 € de frais.
- **Sur le prix** : le pourcentage s'applique au prix total payé, de 1 à 20 %, sans jamais retirer plus que la commission. Avec des frais de 5 %, une réduction de 5 % du prix efface donc la totalité des frais.

Dans les deux cas, le voyageur reçoit toujours son montant entier : c'est Yadony qui gagne moins.

> **Bon à savoir :** quand une grille de [tarification](/aide/tarification) est en vigueur, ses **frais minimum** s'appliquent encore après la réduction. Sur un petit envoi, le gain réel peut donc être plus faible que le pourcentage affiché. Une réduction qui ramène les frais à zéro échappe au minimum : c'est le cas d'une réduction de 100 % des frais, ou d'une réduction sur le prix qui couvre toute la commission.

## Le solde offert

Le solde offert ne se retire pas et ne paie pas un envoi. Il sert seulement à payer les **frais Yadony des colis réglés en espèces**.

## Le plafond de filleuls

Un parrain est récompensé jusqu'au nombre de filleuls réglé. Au-delà, il peut continuer à inviter : ses filleuls gardent leur code de bienvenue, mais il ne gagne plus rien pour eux. Un filleul dont le premier envoi est livré au-delà du plafond reste sans récompense, même si le plafond est relevé ensuite : relever le plafond ne rattrape pas les filleuls déjà passés.

## Suivre le budget

L'onglet **Budget et suivi** montre, pour un mois (du 1er au dernier jour, heure de Paris) :

- le **budget consommé** : les soldes offerts, plus les frais abandonnés par les codes utilisés ;
- les **codes créés** et les **codes utilisés** ;
- les **filleuls inscrits** et ceux dont le **premier envoi a été livré**, y compris ceux au-delà du plafond.

Un code compte seulement quand il est utilisé, pour les frais réellement abandonnés. S'il est rendu après une annulation, il ne compte plus.

Le budget mensuel est facultatif. S'il est rempli, une [alerte](/aide/alertes) est créée quand le **seuil d'alerte** est atteint, puis une autre à 100 %, une seule fois par mois pour chaque seuil.

> **Attention :** le budget prévient, il ne bloque pas. Une récompense de parrainage promise est toujours accordée, même au-delà du budget. Pour réduire le coût, baissez les montants ou le plafond de filleuls.

## Bon à savoir

> **Bon à savoir :** un changement ne vaut que pour la suite. Les codes déjà créés gardent leur pourcentage et leur date de fin, et une récompense déjà débloquée garde les conditions de ce jour-là, même si le parrain ne l'a pas encore choisie.

Pour une campagne ouverte à tous, utilisez plutôt un [code promo](/aide/codes-promo) ou un [code de recharge](/aide/codes-recharge).

## Qui peut le faire

Il faut la permission REWARD_MANAGE (Super admin et Admin, jamais le Support).
