---
id: en-direct
title: "La page En direct : voir si les services marchent"
category: systeme
order: 5
summary: "La ville en 3D montre l'état réel du serveur, de la base et des prestataires. Un bâtiment rouge est en panne ; la liste des erreurs dit où, quand et quoi vérifier."
permission: CONFIG_MANAGE
keywords: en direct, échange, échanges, suivre un message, suivre un paiement, trajet d'un message, supervision, état des services, panne, service en panne, serveur, base de données, Stripe, Mobile Money, pawaPay, Didit, photos, Cloudflare, notifications, Firebase, messages, e-mails, Resend, erreur, erreurs, ville 3D, rouge, lent, instable, temps réel, surveillance, monitoring
routes:
  - path: /en-direct
    label: Ouvrir En direct
---
## À quoi ça sert

La page **En direct** (menu **Système**) montre si les services de Yadony marchent : le serveur, la base de données, les cartes (Stripe), le Mobile Money (pawaPay), l'identité (Didit), les photos, les notifications, les messages et les e-mails. Chaque service est un bâtiment.

## Comprendre les états

- **En marche** : le service répond.
- **Lent** : il répond, mais met plus de temps que d'habitude.
- **Instable** : au moins un appel a échoué dans les cinq dernières minutes.
- **En panne** : les derniers appels ont tous échoué.
- **Pas de mesure** : aucun appel récent, on ne peut rien dire.
- **Désactivé** : le service n'est pas utilisé sur cet environnement.

## Suivre un échange

L'onglet **Échanges** montre les dernières actions : message, demande de kilos, paiement, photo, trajet publié... Cliquez sur une ligne : son trajet s'allume dans la ville et chaque étape s'affiche avec sa durée. **Tout** ajoute les lectures d'écran, **Figer** arrête la liste.

- **Terminé** : tout s'est bien passé.
- **Refusé** : refus normal, par exemple une carte refusée. Ce n'est pas une panne.
- **Incomplet** : l'action est faite, mais un service a échoué en chemin, par exemple la notification.
- **Échec** : l'action n'est pas faite.

Un trait en pointillés est une étape déduite : le serveur ne la voit pas. Aucun nom, numéro, montant ni message n'est affiché.

Une camionnette est un appel réel vers le service. Quand il y en a beaucoup, seules quelques-unes sont dessinées.

## Étapes : comprendre une erreur

1. Ouvrez [En direct](/en-direct).
2. Cliquez sur le bâtiment rouge, ou sur une ligne de la liste **Erreurs**.
3. Lisez l'effet pour l'utilisateur et **À vérifier**.
4. Si un numéro de requête est affiché, copiez-le : il retrouve l'erreur dans les journaux et dans Sentry.

## Bon à savoir

> **Bon à savoir :** la page est en lecture seule. Elle ne coupe et ne redémarre rien.

> **Bon à savoir :** les compteurs et les erreurs repartent de zéro quand le serveur redémarre. Pour l'historique, utilisez Sentry.

> **Attention :** si toute la machine est arrêtée, la console ne s'ouvre plus. Cette page ne remplace pas les alertes envoyées sur Telegram.

> **Bon à savoir :** la page existe aussi dans l'application mobile de la console, onglet **En direct**. Voir [L'application mobile](/aide/application-mobile).

## Qui peut le faire

Il faut la permission CONFIG_MANAGE, que possèdent les rôles Super admin et Admin.
