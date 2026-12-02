-- Société : magasin de départ et magasin d'arrivée d'un trajet, tous deux facultatifs (un côté suffit). Seul un
-- trajet créé par une société en porte ; chaque magasin est un magasin ACTIVE de cette société au moment du choix
-- (contrôlé par le service, sous le verrou de la ligne société que prend aussi l'archivage d'un magasin).
-- Choisir un magasin copie son adresse et ses coordonnées dans pickup_* (départ) ou delivery_* (arrivée) : les
-- anciennes versions de l'app lisent toujours une adresse, et la copie reste figée si le magasin change d'adresse.
ALTER TABLE announcements ADD COLUMN departure_store_id UUID REFERENCES company_stores (id);
ALTER TABLE announcements ADD COLUMN arrival_store_id UUID REFERENCES company_stores (id);

-- « Ce magasin sert-il à un trajet non terminé ? » (archivage) et trajets passant par un magasin.
CREATE INDEX idx_announcements_departure_store ON announcements (departure_store_id)
    WHERE departure_store_id IS NOT NULL;
CREATE INDEX idx_announcements_arrival_store ON announcements (arrival_store_id)
    WHERE arrival_store_id IS NOT NULL;
