-- Appels dans une conversation de questions avant réservation (back #854) : elle n'a pas de colis,
-- donc pas de bid_id. La colonne était NOT NULL (V285) : l'insertion échouait et l'app recevait un
-- faux 409 « appel déjà en cours ». Le lien au colis reste renseigné pour tout appel qui en a un.
ALTER TABLE calls ALTER COLUMN bid_id DROP NOT NULL;
