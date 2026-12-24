-- Shopping en 3 étapes, lot 4 : le voyageur n'a pas répondu à une demande d'achat en ligne sous 24 h. Le client est
-- prévenu une seule fois qu'il peut choisir quelqu'un d'autre ; la discussion, elle, reste ouverte.
ALTER TABLE shopping_parcels ADD COLUMN reply_overdue_notified_at TIMESTAMP;
