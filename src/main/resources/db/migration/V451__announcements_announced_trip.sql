-- V451 : trajet tel qu'il a été annoncé pour la dernière fois (villes et date de départ).
--
-- Dépublier puis republier un trajet prévenait à nouveau ses abonnés et les alertes, jusqu'à trois fois pour le même
-- trajet. Republié à l'identique, il ne prévient plus personne ; avec une autre date ou une autre ville, c'est une
-- nouvelle offre et il est annoncé. NULL = jamais annoncé (brouillon jamais publié).
--
-- Rattrapage : un trajet déjà publié une fois (published_at, V371) est réputé annoncé avec ses valeurs actuelles. Le
-- format est celui d'AnnouncementEntity.markAnnounced : ville de départ|ville d'arrivée|AAAA-MM-JJ.

ALTER TABLE announcements ADD COLUMN IF NOT EXISTS announced_trip VARCHAR(600);

UPDATE announcements
SET announced_trip = departure_city || '|' || arrival_city || '|' || to_char(departure_date, 'YYYY-MM-DD')
WHERE published_at IS NOT NULL AND announced_trip IS NULL;
