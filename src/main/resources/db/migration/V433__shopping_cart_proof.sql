-- Preuve du panier d'un achat en ligne, jointe à la demande pour que le voyageur voie ce qu'il recevra avant
-- d'accepter : lien du panier chez le marchand (HTTPS) ou capture téléversée par l'expéditeur (clé R2 sous
-- bids/{senderId}/), au moins l'un des deux à la création (contrôlé par l'application, pas par la base : les fiches
-- créées avant cette migration n'en ont pas). cart_capture_purged_at : marqueur de purge de la capture, à elle seule,
-- comme capture_purged_at pour les captures de commande.
ALTER TABLE shopping_parcels ADD COLUMN cart_url VARCHAR(500);
ALTER TABLE shopping_parcels ADD COLUMN cart_capture_key VARCHAR(300);
ALTER TABLE shopping_parcels ADD COLUMN cart_capture_purged_at TIMESTAMP;
