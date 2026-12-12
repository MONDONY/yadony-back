-- Carton arrivé après l'annulation du colis achat en ligne : le voyageur le déclare (stray_arrival_at existe déjà,
-- V430) avec jusqu'à quatre photos (clés R2 sous tracking/, séparées par des virgules) et un commentaire libre.
-- Les photos sont revendiquées par le rapprochement R2 (ShoppingPhotoReferenceSource) comme celles de la réception.
ALTER TABLE shopping_parcels ADD COLUMN stray_photo_keys TEXT;
ALTER TABLE shopping_parcels ADD COLUMN stray_comment VARCHAR(500);
