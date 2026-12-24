-- Shopping en 3 étapes, lot 5 : « C'est commandé » se dit sans numéro sous la main. Le numéro s'ajoute plus tard sur la
-- même commande. Aucune donnée existante ne change.
ALTER TABLE shopping_orders ALTER COLUMN order_number DROP NOT NULL;
