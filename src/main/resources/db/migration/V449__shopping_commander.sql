-- Shopping en 3 étapes, lot 5 : commander.
-- « C'est commandé » se dit sans numéro sous la main : il s'ajoute plus tard sur la même commande.
ALTER TABLE shopping_orders ALTER COLUMN order_number DROP NOT NULL;
-- Colis resté à quai : moment où le client a choisi d'attendre le prochain voyage du même voyageur. Sans ce choix, le
-- voyageur ne peut pas l'emporter (le client perdrait son annulation gratuite sans l'avoir voulu).
ALTER TABLE shopping_parcels ADD COLUMN wait_next_trip_at TIMESTAMP;
