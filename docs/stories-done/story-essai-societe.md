# Essai de l'abonnement Yadony Pro des sociétés (lot 4)

**Statut :** implémenté côté back (PR jumelle : portail dony-pro). Rien de déployé.

> **À valider par le propriétaire : la durée de 90 jours.** Elle vient de la proposition de la spec,
> pas d'une décision. Tout passe donc par un réglage, `YADONY_BILLING_COMPANY_TRIAL_DAYS`
> (90 par défaut), modifiable sans livraison de code.

## Règle
- Une **société** (`company/CompanyPolicy.isCompany` : GP Pro validé, raison sociale, pays) a droit à un essai
  gratuit de **90 jours** (`yadony.billing.company-trial-days`).
- **Aucun trajet réalisé** n'est exigé pour elle.
- Condition conservée, pour tous : **jamais client Stripe** (l'identifiant client survit à une résiliation ; résilier
  puis se réabonner ne renouvelle pas l'essai). Une société déjà cliente n'a aucun essai.
- Si le réglage société est absent, nul ou à 0 : la société **retombe sur la règle standard** (7 jours si elle a déjà
  réalisé un trajet, nature `STANDARD`), soit le comportement d'avant ce lot.
- Tout autre compte : règle inchangée (7 jours, un trajet réalisé, jamais client Stripe).
- Plafond : une durée au-dessus de 730 jours (maximum de Stripe), pour l'essai standard ou celui des sociétés, est
  **refusée au démarrage** avec un message qui nomme la variable. Choix : un déploiement qui échoue bruyamment plutôt
  qu'un essai rogné en silence ou un Checkout en erreur pour chaque abonné.
- Un seul calcul, `ProTrialPolicy.offerFor(userId)`, rend la durée et la nature (`TrialOffer`).
- **Carte demandée au départ** : la session Checkout en mode abonnement pose `payment_method_collection=always`.
  Rien n'est prélevé pendant l'essai.

## Réalisation
- `BillingProperties.companyTrialDays` + `companyTrialDaysOrNull()` ; `application.yml` et `application-prod.yml`
  `company-trial-days: ${YADONY_BILLING_COMPANY_TRIAL_DAYS:90}`.
- Workflows `deploy-prod.yml` et `deploy-staging.yml` : `YADONY_BILLING_COMPANY_TRIAL_DAYS=${{ vars.… || '90' }}`.
  Le repli évite qu'une variable GitHub vide (donc valeur vide, donc pas d'essai) coupe l'essai sans le dire.
- Port `billing/port/CompanyStatus`, adaptateur `company/CompanyStatusAdapter` (délègue à `CompanyPolicy`) : pas
  d'injection de service entre paquets.
- `ProTrialPolicy.offerFor` : `Optional<TrialOffer(days, kind)>`, kind `COMPANY` ou `STANDARD`.
- Fin de période exacte : à `checkout.session.completed`, l'abonnement est lu chez Stripe (`trial_end` s'il est
  devant nous, sinon `current_period_end` de la ligne). La facture à 0 € de l'essai (`invoice.paid`) arrive souvent
  avant la session, ne trouve aucune ligne et n'est jamais rejouée : sans cette lecture, un essai de 90 jours
  se terminait au bout de 32 jours. La borne provisoire (32 ou 366 jours) ne reste que si Stripe est injoignable.
- `GET /billing/subscription` : nouveau champ `trialKind` (`@JsonInclude(NON_NULL)`, absent sans essai).
  Le portail qui ne le lit pas garde son comportement actuel.
- Fiche assistant `abonnement-pro-societe` (FR et EN).

## Critères d'acceptation
- Étant donné une société sans trajet réalisé et jamais cliente Stripe, quand elle lit `/billing/subscription`,
  alors `trialEligible` vaut vrai, `trialDays` 90 et `trialKind` `COMPANY`.
- Étant donné la même société, quand elle ouvre le Checkout, alors Stripe reçoit `trial_period_days=90` et
  `payment_method_collection=always`.
- Étant donné une société déjà cliente Stripe, alors aucun essai.
- Étant donné un compte qui n'est pas une société, alors 7 jours et `STANDARD` s'il a réalisé un trajet, sinon rien.

## Points ouverts
- Valider la durée de 90 jours (propriétaire).
- Pas de webhook `trial_will_end` : aucun rappel avant la fin de l'essai (hors périmètre de ce lot).
- Variable `YADONY_BILLING_COMPANY_TRIAL_DAYS` à poser (ou laisser au repli 90) dans les variables GitHub
  des environnements staging et prod avant déploiement.
