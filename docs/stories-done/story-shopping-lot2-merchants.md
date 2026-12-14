# Story : Shopping lot 2, la vitrine, partie back (liste des boutiques)

Suite du lot 1 (`story-shopping-lot1-back.md`). Le back sert la liste des boutiques que l'app affiche dans la partie
Shopping de l'accueil. Aucune migration, aucune table.

## Route

`GET /config/shopping-merchants`, publique (sous `/config/**`, `permitAll`, invités compris : aucun changement de
`SecurityConfig`, verrouillé par `GuestAuthorizationIT.guestCanReadShoppingMerchants`). Servie même quand
`yadony.shopping.enabled` est faux : l'app ne l'appelle que drapeau allumé.

```json
{"merchants":[{"code":"zara","name":"Zara","startUrl":"https://www.zara.com/fr/","categories":["fashion"],"deliveryDays":5,"order":3}]}
```

- Champs nuls absents (`deliveryDays` est facultatif), boutiques `active: false` omises, tri par `order`.
- `categories` part en codes (`fashion, electronics, beauty, home, sport, other`) : l'app les traduit, la réponse ne
  dépend pas de la langue.
- `ShoppingMerchantResponse(code, name, startUrl, categories, deliveryDays, order)` dans `shopping/dto/`, enveloppe
  `ShoppingMerchantsResponse`.

## Catalogue

`src/main/resources/shopping/merchants.yml`, un seul fichier pour tous les environnements : une modification n'a d'effet
qu'après un déploiement du back. Première liste (adresses françaises) : Shein, Amazon, Zara, ASOS, H&M, Zalando.

`ShoppingMerchantCatalog` le lit au démarrage (SnakeYAML `SafeConstructor`, clés en double refusées) et refuse de
démarrer si une règle est violée : codes uniques `[a-z0-9-]{1,40}`, nom de 1 à 80 caractères, `startUrl` en https avec un
hôte, catégories dans la liste fermée (au moins une), `deliveryDays` de 1 à 60 si présent, `order` obligatoire et unique
(boutiques inactives comprises), clé inconnue refusée, au moins une boutique active.

## Assistant

Fiches `achat-en-ligne` FR et EN : route `/shopping` (libellé « Shopping ») ajoutée, texte complété (choisir une
boutique dans la partie Shopping de l'accueil, remplir son panier, chercher un voyageur avant de payer). Le bouton
« Y aller » ne fonctionne dans l'app qu'une fois la route `/shopping` créée par la PR app jumelle.

## Tests

`ShoppingMerchantCatalogTest` (catalogue réel, fichiers invalides), `ShoppingMerchantsControllerTest` (anonyme, invité,
JSON exact, inactive absente, champs nuls absents), `GuestAuthorizationIT`, `KnowledgeBaseFichesTest`.
