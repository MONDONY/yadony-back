-- Rétention des photos du carton arrivé après l'annulation (stray_photo_keys, V431) : un marqueur à elles, distinct de
-- photos_purged_at (photos de réception). Sans lui, la purge des photos de réception aurait cessé de revendiquer à tort
-- celles du carton, ou l'inverse.
ALTER TABLE shopping_parcels ADD COLUMN stray_photos_purged_at TIMESTAMP;
