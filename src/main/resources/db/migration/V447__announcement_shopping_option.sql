-- Shopping en 3 étapes, lot 3 : « Je reçois des achats en ligne », dit une fois par le voyageur sur son trajet.
-- L'adresse (carnet du voyageur) et le nom sur le colis ne sont servis qu'à lui ; les autres savent seulement que le
-- trajet reçoit des achats, et jusqu'à quel poids. shopping_option_at : dernier réglage, repris par les dates suivantes
-- d'une série ou d'une récurrence et proposé au trajet suivant.
ALTER TABLE announcements ADD COLUMN shopping_enabled BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE announcements ADD COLUMN shopping_max_kg NUMERIC(5, 2);
ALTER TABLE announcements ADD COLUMN shopping_pickup_address_id UUID;
ALTER TABLE announcements ADD COLUMN shopping_recipient_name VARCHAR(120);
ALTER TABLE announcements ADD COLUMN shopping_option_at TIMESTAMP;

ALTER TABLE announcements ADD CONSTRAINT chk_announcements_shopping_max_kg
    CHECK (shopping_max_kg IS NULL OR shopping_max_kg > 0);
-- Allumée, l'option est complète : le voyageur accepte ensuite sans rien ressaisir.
ALTER TABLE announcements ADD CONSTRAINT chk_announcements_shopping_option_complete
    CHECK (NOT shopping_enabled
        OR (shopping_pickup_address_id IS NOT NULL AND shopping_recipient_name IS NOT NULL
            AND shopping_option_at IS NOT NULL));

CREATE INDEX idx_announcements_shopping_option_last
    ON announcements (traveler_id, shopping_option_at DESC) WHERE shopping_option_at IS NOT NULL;
